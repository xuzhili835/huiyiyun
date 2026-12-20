package com.huiyi.modules.knowledge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huiyi.modules.knowledge.dto.KbIngestDTO;
import com.huiyi.modules.knowledge.embed.EmbeddingProvider;
import com.huiyi.modules.knowledge.ingest.TextChunker;
import com.huiyi.modules.knowledge.mapper.KnowledgeChunkMapper;
import com.huiyi.modules.knowledge.mapper.KnowledgeDocumentMapper;
import com.huiyi.modules.knowledge.model.KnowledgeChunk;
import com.huiyi.modules.knowledge.model.KnowledgeDocument;
import com.huiyi.modules.knowledge.model.Retrieval;
import com.huiyi.modules.knowledge.store.VectorHit;
import com.huiyi.modules.knowledge.store.VectorStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识库编排:导入(切块→嵌入→入向量库 + 落库)、检索(嵌入查询→向量召回→回表取文本)、删除。
 *
 * 刻意把"向量放哪""用什么模型嵌入"委托给可插拔件(EmbeddingProvider / VectorStore),
 * 本类只管业务编排——这样换向量库 / 换嵌入模型都不用动这里。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeService {

    private final KnowledgeDocumentMapper docMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final EmbeddingProvider embedding;
    private final VectorStore vectorStore;
    private final TextChunker chunker;
    private final ObjectMapper objectMapper;

    /** 相关度阈值:向量召回余弦得分低于此值视为不相关并丢弃(防假命中冒充命中、挤掉通用知识回退)。经 huiyi.kb.retrieval.min-score 可调。 */
    @Value("${huiyi.kb.retrieval.min-score:0.40}")
    private double minScore;

    /** 导入一篇文档:切块 → 每块嵌入 → 写向量库 + 落库。返回文档 id(重复内容返回已有 id,不重复建索引)。 */
    @Transactional
    public Long ingest(KbIngestDTO dto, Long userId) {
        String text = dto.getText();
        String hash = sha256(text);

        KnowledgeDocument dup = docMapper.selectOne(new LambdaQueryWrapper<KnowledgeDocument>()
                .eq(KnowledgeDocument::getContentHash, hash).last("limit 1"));
        if (dup != null) {
            log.info("kb ingest skipped(duplicate) doc={} hash={}", dup.getId(), hash);
            return dup.getId();
        }

        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setTitle(dto.getTitle());
        doc.setSourceType(dto.getSourceType() == null ? "manual" : dto.getSourceType());
        doc.setSourceRef(dto.getSourceRef());
        doc.setContentHash(hash);
        doc.setStatus("ACTIVE");
        doc.setScope(resolveScope(dto.getScope()));
        doc.setCreatedBy(userId);
        doc.setCreatedAt(LocalDateTime.now());
        docMapper.insert(doc);

        // 子父两级切块:父块(上下文) + 子块(嵌入/检索单元);命中子块时返回父块文本(召回子块、返回父块)
        List<TextChunker.ParentChunk> parents = chunker.split(text);
        String metaJson = buildMeta(doc);
        int ordinal = 0;
        for (TextChunker.ParentChunk pc : parents) {
            for (String piece : pc.getChildren()) {
                int ord = ordinal++;
                KnowledgeChunk row = new KnowledgeChunk();
                row.setDocId(doc.getId());
                row.setOrdinal(ord);
                row.setParentIndex(pc.getIndex());
                row.setParentText(pc.getText());
                row.setText(piece);
                row.setTokenCount(piece.length());
                row.setMetadata(metaJson);
                row.setCreatedAt(LocalDateTime.now());
                chunkMapper.insert(row);

                float[] vec = embedding.embed(piece);
                vectorStore.upsert(vectorKey(doc.getId(), ord), vec,
                        Map.of("docId", String.valueOf(doc.getId()),
                                "ordinal", String.valueOf(ord),
                                "scope", doc.getScope()));
            }
        }
        doc.setChunkCount(ordinal);
        docMapper.updateById(doc);
        log.info("kb ingest doc={} parents={} chunks={} emb={}", doc.getId(), parents.size(), ordinal, embedding.name());
        return doc.getId();
    }

    /** 精确标识符提取:字母开头≥5位(批文 H20000102)或数字开头≥6位(信用代码 91321200YZJ01、电话 139…)。
     *  bge-m3 等语义嵌入对字母数字串表征极弱,"H20000102 是什么药"纯向量检索大概率召回失败——
     *  此类查询先走 SQL 精确层(LIKE 命中文本),语义层仅作补充。 */
    private static final java.util.regex.Pattern EXACT_TOKEN =
            java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9]{4,}|[0-9][A-Za-z0-9]{5,}");

    /** 检索:① 查询含精确标识符 → SQL LIKE 精确层(行级校验后置顶,score=0.99);
     *  ② 语义层:嵌入 → 向量库 topK(scope 行级过滤)→ minScore 过滤;两层按 docId:ordinal 去重合并。
     *  注意:query 应为"独立完整的问题"(多轮追问需先经 ChatProvider.rewrite 消解代词,由 RagService 负责)——
     *  嵌入模型不理解上下文,直接嵌入"它有什么注意事项"会召回错误文档。 */
    public List<Retrieval> search(String query, int topK, Set<String> allowedScopes) {
        List<Retrieval> raw = new ArrayList<>();   // 子块级候选:精确层在前,语义层按分降序
        java.util.Set<String> seenChild = new java.util.HashSet<>();   // "docId:ordinal" 去重(精确层优先,语义层不重复)

        // ① 精确层:标识符 LIKE 命中的块置顶(确定性 > 语义相似度;不受 minScore 约束)
        String token = firstExactToken(query);
        int exactCnt = 0;
        if (token != null) {
            List<KnowledgeChunk> rows = chunkMapper.selectList(new LambdaQueryWrapper<KnowledgeChunk>()
                    .like(KnowledgeChunk::getText, token)
                    .last("limit " + Math.max(topK, 5)));
            for (KnowledgeChunk ck : rows) {
                KnowledgeDocument doc = docMapper.selectById(ck.getDocId());
                if (doc == null) continue;
                String scope = doc.getScope() == null ? "GLOBAL" : doc.getScope();
                if (allowedScopes != null && !allowedScopes.contains(scope)) {
                    continue;   // 精确层同样受行级隔离:批文命中的文档若无权可见,不返回(防侧信道)
                }
                if (seenChild.add(ck.getDocId() + ":" + ck.getOrdinal())) {
                    raw.add(new Retrieval(ck, 0.99));
                    exactCnt++;
                }
            }
        }

        // ② 语义层
        float[] q = embedding.embed(query);
        List<VectorHit> hits = vectorStore.search(q, topK, allowedScopes);
        for (VectorHit h : hits) {
            if (h.getScore() < minScore) continue;   // 低于阈值=不相关,丢弃(避免假命中挤掉通用知识回退)
            String[] parts = h.getId().split(":");
            if (parts.length != 2) {
                continue;
            }
            long docId = Long.parseLong(parts[0]);
            int ordinal = Integer.parseInt(parts[1]);
            if (!seenChild.add(docId + ":" + ordinal)) {
                continue;   // 精确层已收,不重复
            }
            KnowledgeChunk ck = chunkMapper.selectOne(new LambdaQueryWrapper<KnowledgeChunk>()
                    .eq(KnowledgeChunk::getDocId, docId)
                    .eq(KnowledgeChunk::getOrdinal, ordinal)
                    .last("limit 1"));
            if (ck != null) {
                raw.add(new Retrieval(ck, h.getScore()));
            }
        }

        // ③ 子块命中 → 父块合并:同一父块被多个子块命中只保留一次(取最高分),换回父块文本
        //    ("召回子块、返回父块":子块小而准负责匹配,父块上下文完整负责喂 LLM)。
        Map<String, Retrieval> merged = new LinkedHashMap<>();
        for (Retrieval r : raw) {
            KnowledgeChunk ck = r.getChunk();
            String groupKey = ck.getDocId() + ":" + (ck.getParentIndex() != null ? "p" + ck.getParentIndex() : "c" + ck.getOrdinal());
            Retrieval ex = merged.get(groupKey);
            if (ex == null) {
                merged.put(groupKey, new Retrieval(parentView(ck), r.getScore()));
            } else if (r.getScore() > ex.getScore()) {
                ex.setScore(r.getScore());
            }
        }
        List<Retrieval> out = new ArrayList<>(merged.values());
        if (out.size() > topK) {
            out = new ArrayList<>(out.subList(0, topK));   // 精确层优先占坑,语义层补足
        }
        // 诊断:打印候选 topK 的分数(过滤前,降序)+ 精确层命中数 + 过 minScore 保留数,便于精调 min-score。
        if (log.isInfoEnabled() && (!hits.isEmpty() || exactCnt > 0)) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < hits.size(); i++) {
                if (i > 0) sb.append(',');
                VectorHit hh = hits.get(i);
                String id = hh.getId();
                int c = id == null ? -1 : id.indexOf(':');   // id 形如 "{docId}:{ordinal}"
                sb.append(String.format("%.3f@%s", hh.getScore(), c > 0 ? id.substring(0, c) : id));
            }
            String qs = query == null ? "" : (query.length() > 30 ? query.substring(0, 30) : query);
            log.info("kb retrieve q='{}' minScore={} exact={} semCand=[{}] kept={}",
                    qs, minScore, exactCnt, sb, out.size());
        }
        return out;
    }

    /** 命中子块 → 返回父块视图:文本换成父块全文,ordinal 换成父块序号(来源定位到父块);旧数据(无父块)原样返回。 */
    private static KnowledgeChunk parentView(KnowledgeChunk ck) {
        if (ck.getParentText() == null || ck.getParentText().isBlank()) {
            return ck;
        }
        KnowledgeChunk v = new KnowledgeChunk();
        v.setId(ck.getId());
        v.setDocId(ck.getDocId());
        v.setOrdinal(ck.getParentIndex() == null ? ck.getOrdinal() : ck.getParentIndex());
        v.setParentIndex(ck.getParentIndex());
        v.setParentText(ck.getParentText());
        v.setText(ck.getParentText());
        v.setTokenCount(ck.getParentText().length());
        v.setMetadata(ck.getMetadata());
        v.setCreatedAt(ck.getCreatedAt());
        return v;
    }

    /** 取第一个"像精确标识符"的 token(全大写批文/长短号;普通英文单词如 antibiotic 长度≥8 也会命中,
     *  但 LIKE 不中即无副作用,只多一次轻量 SQL,可接受)。 */
    private static String firstExactToken(String query) {
        if (query == null) return null;
        java.util.regex.Matcher m = EXACT_TOKEN.matcher(query);
        return m.find() ? m.group() : null;
    }

    public List<KnowledgeDocument> listDocs() {
        return docMapper.selectList(new LambdaQueryWrapper<KnowledgeDocument>()
                .orderByDesc(KnowledgeDocument::getCreatedAt));
    }

    /** 删除文档:逐块清向量 → 删块行 → 删文档行。幂等(不存在的 id 不报错)。 */
    @Transactional
    public void deleteDoc(Long docId) {
        List<KnowledgeChunk> chunks = chunkMapper.selectList(new LambdaQueryWrapper<KnowledgeChunk>()
                .eq(KnowledgeChunk::getDocId, docId));
        for (KnowledgeChunk c : chunks) {
            vectorStore.delete(vectorKey(docId, c.getOrdinal()));
        }
        chunkMapper.delete(new LambdaQueryWrapper<KnowledgeChunk>().eq(KnowledgeChunk::getDocId, docId));
        docMapper.deleteById(docId);
        log.info("kb delete doc={} (chunks={}, vectors cleared)", docId, chunks.size());
    }

    private static String vectorKey(Long docId, int ordinal) {
        return docId + ":" + ordinal;
    }

    /** 规整 scope:空值退化为 GLOBAL(公共,默认可见)。 */
    private static String resolveScope(String scope) {
        return (scope == null || scope.isBlank()) ? "GLOBAL" : scope;
    }

    private String buildMeta(KnowledgeDocument d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", d.getTitle());
        m.put("sourceType", d.getSourceType());
        try {
            return objectMapper.writeValueAsString(m);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) {
                sb.append(String.format("%02x", x));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";   // 极端情况退化:空 hash → 不去重(不影响导入)
        }
    }
}
