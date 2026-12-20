package com.huiyi.modules.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huiyi.common.security.CurrentUser;
import com.huiyi.common.security.SecurityContextHolder;
import com.huiyi.modules.knowledge.dto.ChatTurn;
import com.huiyi.modules.knowledge.llm.ChatProvider;
import com.huiyi.modules.knowledge.model.Retrieval;
import com.huiyi.modules.knowledge.vo.KbAnswerVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 检索增强生成(RAG)的 G:把检索命中的片段喂给 LLM 作答,并连同可溯源的来源一起返回。
 *
 * 返回来源片段(不止给答案)是有意为之——让答案可溯源、可核对,抑制"一本正经地胡说"。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagService {

    private final KnowledgeService knowledgeService;
    private final ChatProvider chatProvider;
    private final KbScopeResolver scopeResolver;
    private final ObjectMapper objectMapper;
    private final KbLiveDataProvider liveData;
    private final Reranker reranker;

    public KbAnswerVO ask(String query, List<ChatTurn> history, int topK) {
        CurrentUser u = SecurityContextHolder.get();
        Integer role = u == null ? null : u.getRole();
        Set<String> scopes = scopeResolver.visibleScopes(u);

        // 多轮历史瘦身:只取最近 3 轮、每条截断 300 字,防止历史膨胀拖慢 DeepSeek-V3 多轮作答(第 2 问起的"等很久")
        List<ChatTurn> hist = trimHistory(history);

        // 多轮指代消解(修"追问检索失效"):嵌入模型无上下文,直接检索"它有什么注意事项"会召回错文档。
        // 改写仅用于检索;作答仍喂原句 + 历史(生成模型可结合上文)。失败自动回退原句,不影响作答。
        String searchQuery = hist.isEmpty() ? query : chatProvider.rewrite(query, hist);
        if (!searchQuery.equals(query)) {
            log.info("kb rewrite: '{}' -> '{}'", abbrev(query, 40), abbrev(searchQuery, 60));
        }
        // 二阶段检索:粗召回多取一些候选(2 倍,下限 8)→ rerank 交叉编码器精排 → 取 topK 喂 LLM。
        // reranker 未启用(key 为空或开关关)时退化为原 topK 粗召回,行为不变。
        int candidateK = reranker.isActive() ? Math.max(topK * 2, 8) : topK;
        List<Retrieval> hits = reranker.rerank(searchQuery, knowledgeService.search(searchQuery, candidateK, scopes), topK);

        // 把「可跳转目的地目录」追加进给 LLM 的提问(让 LLM 自定动作、但只能从合法路由选);
        // 日志记的是原始 query(controller 侧 dto.getQuery()),不被这段指令污染。
        String qForLlm = query + KbActionParser.promptCatalog(role);

        // 动态业务数据注入(意图→行级查库→preamble):平台规模/药品库存/需求单等"现在怎么样"类
        // 高频提问,静态文档答不了(答了也陈旧)。详见 KbLiveDataProvider;无意图/无权限返回 null。
        String livePreamble = liveData.preambleFor(query, u);

        KbAnswerVO vo = new KbAnswerVO();
        boolean hasLocal = !hits.isEmpty();
        List<String> passages = new ArrayList<>();

        try {
            if (!hasLocal && livePreamble == null) {
                // 双能力:本地 0 命中、且非计数问题 → 回退到模型通用知识(mode=general,前端显「通用知识·非本平台数据」标识)。
                vo.setAnswer(chatProvider.answerGeneral(qForLlm, hist));
                vo.setSources(new ArrayList<>());
                vo.setMode("general");
                log.info("kb ask q='{}' hits=0 -> general-knowledge fallback chat={}", abbrev(query, 40), chatProvider.name());
            } else {
                // 有本地命中,或注入了实时数据:严格按资料/实时数据作答——仅依据资料、无依据说明、标来源。
                // 资料 [1..n] 与 sources 列表一一对应;实时规模走 preamble(编号体系之外)——修引用序号错位。
                for (Retrieval r : hits) {
                    passages.add(r.getChunk().getText());
                }
                vo.setAnswer(chatProvider.answer(qForLlm, passages, livePreamble, hist));
                List<KbAnswerVO.Source> sources = new ArrayList<>(hits.size());
                for (Retrieval r : hits) {
                    KbAnswerVO.Source s = new KbAnswerVO.Source();
                    s.setDocId(r.getChunk().getDocId());
                    s.setTitle(parseTitle(r.getChunk().getMetadata()));
                    s.setOrdinal(r.getChunk().getOrdinal());
                    s.setSnippet(truncate(r.getChunk().getText(), 120));
                    s.setScore(r.getScore());
                    sources.add(s);
                }
                vo.setSources(sources);
                vo.setMode("local");
                log.info("kb ask q='{}' hits={} liveData={} chat={}", abbrev(query, 40), hits.size(), livePreamble != null, chatProvider.name());
            }
        } catch (KbUnavailableException e) {
            // 作答服务不可用(网络断连 / HTTP 非 2xx / key 失效等)是异常,不是答案——
            // 不得把异常文本(如「Connection reset」)当成答案,更不能错挂在「通用知识·非本平台数据」标签下。
            // 清晰标 error + 友好提示重试,跳过拒答检测/动作解析(异常答案不参与)。
            log.warn("kb ask provider unavailable: {}", e.getMessage());
            vo.setAnswer("知识库服务暂时不可用,请稍后重试。");
            vo.setSources(new ArrayList<>());
            vo.setMode("error");
            return vo;
        }

        // 统一收口:若 LLM 判越界拒答(prompt 定死的拒绝话术),清掉松匹配来源、标 out_of_scope。
        // 避免"礼貌拒答却列 5 条来源"的矛盾显示——被清来源本就与答案无关;controller 侧日志据此记「越界提问」。
        if (KbRefusalDetector.isRefusal(vo.getAnswer())) {
            vo.setSources(new ArrayList<>());
            vo.setMode("out_of_scope");
        }

        // 同理收口"暂无数据"答案(修"答案说没数据却列来源"):LLM 明说资料答不了且未引用任何 [n] →
        // 来源与答案无关,清掉防误导溯源;若答案仍引用了 [n](资料提供了部分信息)则保留。
        // mode 不动(仍是 local——确曾检索,只是资料不足),与 out_of_scope(整个提问越界)语义不同。
        if (KbRefusalDetector.isNoDataAnswer(vo.getAnswer())) {
            vo.setSources(new ArrayList<>());
        }

        // 实时数据标注兜底:注入过 live preamble 但模型漏写「(实时数据)」(实测偶发)→ 末尾统一补注。
        // 拒答/无数据答案不补(那两类未使用实时数据)。确定性保证:凡含实时数据的回答必带标注。
        if (livePreamble != null && vo.getAnswer() != null
                && !vo.getAnswer().contains("(实时数据)")
                && !KbRefusalDetector.isRefusal(vo.getAnswer())
                && !KbRefusalDetector.isNoDataAnswer(vo.getAnswer())) {
            vo.setAnswer(vo.getAnswer() + "\n(注:库存/需求单/计数等为实时数据,由系统自动查询注入,以业务页面为准)");
        }

        // 确定性答案后校验(零额外 LLM 调用、毫秒级):引用编号越界剔除、无引用结论标记、数字溯源比对。
        // 只对 local 模式且有来源的答案生效(general 模式无资料可校验,out_of_scope/error 已清来源)。
        if ("local".equals(vo.getMode()) && vo.getSources() != null && !vo.getSources().isEmpty()
                && vo.getAnswer() != null) {
            AnswerPostChecker.Result pr = AnswerPostChecker.check(vo.getAnswer(), passages, livePreamble);
            vo.setAnswer(pr.getCleanedAnswer());
            KbAnswerVO.PostCheck pc = new KbAnswerVO.PostCheck();
            pc.setPassed(pr.getIssues().isEmpty());
            pc.setIssues(pr.getIssues());
            pc.setUnverifiedNumbers(pr.getUnverifiedNumbers());
            vo.setPostCheck(pc);
            if (!pc.isPassed()) {
                log.warn("kb post-check q='{}' issues={} unverified={}", abbrev(query, 40), pr.getIssues(), pr.getUnverifiedNumbers());
            }
        }

        // 解析 LLM 在回答末尾追加的 [[ACTION|...]] 标记 → 结构化动作(按角色白名单校验)+ 剔除正文标记
        KbActionParser.apply(vo, role, query);
        return vo;
    }

    @SuppressWarnings("unchecked")
    private String parseTitle(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank()) {
            return "";
        }
        try {
            Object t = objectMapper.readValue(metadataJson, Map.class).get("title");
            return t == null ? "" : t.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 多轮历史瘦身:取最近 3 轮、每条内容截断 300 字,减小喂给 LLM 的 prompt(防多轮作答越问越慢)。 */
    private static List<ChatTurn> trimHistory(List<ChatTurn> history) {
        if (history == null || history.isEmpty()) return List.of();
        int from = Math.max(0, history.size() - 3);
        List<ChatTurn> out = new ArrayList<>(history.size() - from);
        for (int i = from; i < history.size(); i++) {
            ChatTurn t = history.get(i);
            if (t == null || t.getRole() == null || t.getContent() == null) continue;
            String c = t.getContent();
            if (c.length() > 300) c = c.substring(0, 300);
            ChatTurn nt = new ChatTurn();
            nt.setRole(t.getRole());
            nt.setContent(c);
            out.add(nt);
        }
        return out;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String abbrev(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
