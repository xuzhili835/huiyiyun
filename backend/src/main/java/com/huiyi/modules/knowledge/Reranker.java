package com.huiyi.modules.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.huiyi.modules.knowledge.model.Retrieval;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 二阶段精排（Rerank）：粗召回（精确标识符 + 向量）先拉一批候选，再用交叉编码器模型
 * （SiliconFlow 的 BAAI/bge-reranker-v2-m3）对 (query, 片段) 逐对打分重排，只把 topK 喂给 LLM。
 * <p>和"召回"的区别：向量是双塔分别编码算余弦（快、粗）；reranker 是 query 和文档一起进模型联合编码（慢、准），
 * 所以只对少量候选跑第二段。粗召回求"不漏"，精排求"排得准、上下文干净"。</p>
 * <p>精确层命中（score≥0.99，确定性置顶，如批文号/信用代码）不参与重排、始终置顶；只精排语义候选。
 * 失败安全：接口异常/超时直接退回粗召回原始顺序（截断 topK），不影响问答主链路。</p>
 */
@Slf4j
@Component
public class Reranker {

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final boolean enabled;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    public Reranker(@Value("${huiyi.kb.siliconflow.base-url:https://api.siliconflow.cn}") String baseUrl,
                    @Value("${huiyi.kb.siliconflow.api-key:}") String apiKey,
                    @Value("${huiyi.kb.rerank.enabled:true}") boolean enabled,
                    @Value("${huiyi.kb.rerank.model:BAAI/bge-reranker-v2-m3}") String model) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.model = model;
        this.enabled = enabled;
        log.info("kb reranker: active={} model={}", isActive(), model);
    }

    /** 是否启用（配置开 && 有 key）。 */
    public boolean isActive() {
        return enabled && apiKey != null && !apiKey.isBlank();
    }

    /** 精排入口：精确层命中置顶不动；语义候选 rerank 后取前 topK。 */
    public List<Retrieval> rerank(String query, List<Retrieval> hits, int topK) {
        if (hits == null || hits.isEmpty()) return List.of();
        if (!isActive() || hits.size() <= 1) return truncate(hits, topK);

        List<Retrieval> exact = new ArrayList<>();
        List<Retrieval> sem = new ArrayList<>();
        for (Retrieval r : hits) {
            if (r.getScore() >= 0.99) exact.add(r);
            else sem.add(r);
        }
        int remain = Math.max(0, topK - exact.size());
        if (sem.isEmpty() || remain == 0) {
            List<Retrieval> out = new ArrayList<>(exact);
            out.addAll(sem);
            return truncate(out, topK);
        }
        try {
            List<Retrieval> reranked = callRerank(query, sem, remain);
            List<Retrieval> out = new ArrayList<>(exact);
            out.addAll(reranked);
            if (log.isInfoEnabled()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < out.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(String.format("%.3f", out.get(i).getScore()));
                }
                log.info("kb rerank q='{}' cand={} exact={} -> kept={} scores=[{}]",
                        abbrev(query, 30), sem.size(), exact.size(), out.size(), sb);
            }
            return out;
        } catch (Exception e) {
            log.warn("kb rerank failed, fallback to coarse order: {}", e.getMessage());
            return truncate(hits, topK);
        }
    }

    private List<Retrieval> callRerank(String query, List<Retrieval> candidates, int topN) throws Exception {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.put("query", query);
        ArrayNode docs = body.putArray("documents");
        for (Retrieval r : candidates) {
            String t = (r.getChunk() == null || r.getChunk().getText() == null) ? "" : r.getChunk().getText();
            docs.add(t.length() > 4000 ? t.substring(0, 4000) : t);
        }
        body.put("top_n", Math.min(topN, candidates.size()));
        body.put("return_documents", false);

        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/rerank"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2) {
            throw new RuntimeException("HTTP " + resp.statusCode() + " " + abbrev(resp.body(), 120));
        }
        JsonNode root = mapper.readTree(resp.body());
        JsonNode results = root.get("results");
        if (results == null || !results.isArray()) {
            throw new RuntimeException("响应缺 results");
        }
        List<Retrieval> ordered = new ArrayList<>();
        for (JsonNode it : results) {
            int idx = it.path("index").asInt(-1);
            double score = it.path("relevance_score").asDouble(0);
            if (idx < 0 || idx >= candidates.size()) continue;
            ordered.add(new Retrieval(candidates.get(idx).getChunk(), score));
        }
        if (ordered.isEmpty()) {
            throw new RuntimeException("rerank 无有效结果");
        }
        ordered.sort((a, b) -> Double.compare(b.getScore(), a.getScore()));
        return ordered.size() <= topN ? ordered : new ArrayList<>(ordered.subList(0, topN));
    }

    private static List<Retrieval> truncate(List<Retrieval> hits, int topK) {
        if (hits == null) return List.of();
        return hits.size() <= topK ? new ArrayList<>(hits) : new ArrayList<>(hits.subList(0, topK));
    }

    private static String abbrev(String s, int max) {
        if (s == null) return "";
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }
}
