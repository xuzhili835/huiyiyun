package com.huiyi.modules.knowledge.llm;

import com.huiyi.modules.knowledge.dto.ChatTurn;

import java.util.List;

/**
 * 大模型作答:把"用户问题 + 检索到的知识片段"组织成自然语言回答(RAG 的 G)。
 *
 * 抽成接口让 LLM 可插拔:框架默认 {@code TemplatedChatProvider}(不调任何模型,只把命中片段拼成"证据",
 * 用于在未接 LLM 时验证检索链路);接真实模型时实现一个 Bean(本地 Ollama qwen / DashScope / OpenAI 兼容接口)覆盖即可。
 */
public interface ChatProvider {

    /**
     * 基于检索到的知识片段作答。
     *
     * @param query     用户当前问题
     * @param passages  命中的知识片段文本(已按相关度降序)
     * @param history   最近若干轮对话(多轮记忆,使追问能结合上文消解指代;可空)
     * @return 自然语言回答
     */
    String answer(String query, List<String> passages, List<ChatTurn> history);

    /**
     * 带前置声明的作答:preamble(如平台实时规模)是资料编号体系【之外】的系统注入信息,
     * 不占 [n] 编号——使 LLM 的引用编号与调用方返回的来源列表严格对齐(修引用序号错位)。
     * 默认忽略 preamble 转发到两参版本,保证未覆盖此方法的实现(如 TemplatedChatProvider)照常工作。
     *
     * @param preamble  系统注入信息(可空:空则与两参版本行为一致)
     */
    default String answer(String query, List<String> passages, String preamble, List<ChatTurn> history) {
        return answer(query, passages, history);
    }

    /**
     * 本地知识库 0 命中时的回退作答(双能力):用模型自身通用知识回答,不依赖本地资料。
     * 调用方(RagService)负责在结果上标注「通用知识,非本平台数据」。
     *
     * @param query   用户当前问题
     * @param history 最近若干轮对话(多轮记忆;可空)
     * @return 基于通用知识的回答
     */
    String answerGeneral(String query, List<ChatTurn> history);

    /**
     * 多轮指代消解(检索前预处理):把含代词/省略的追问(「它有什么注意事项」)改写成独立完整的问题,
     * 供嵌入检索用——嵌入模型不理解上下文,不改写会召回错文档、答案却看似正确(修多轮检索失效)。
     * 仅用于检索;作答仍喂原句 + 历史(生成模型可自行结合上文)。
     * 默认原样返回(stub 实现无模型可用);失败也应回退原句,不抛异常——改写是尽力而为,不能拖垮作答。
     *
     * @param query   用户最新提问(原文)
     * @param history 最近若干轮对话(用于消解代词;可空)
     * @return 改写后的独立问题;无法改写时返回原句
     */
    default String rewrite(String query, List<ChatTurn> history) {
        return query;
    }

    default String name() {
        return "unknown";
    }
}
