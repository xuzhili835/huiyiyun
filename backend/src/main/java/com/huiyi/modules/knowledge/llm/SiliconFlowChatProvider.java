package com.huiyi.modules.knowledge.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.huiyi.modules.knowledge.KbUnavailableException;
import com.huiyi.modules.knowledge.dto.ChatTurn;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * SiliconFlow 作答(OpenAI 兼容 /v1/chat/completions),默认模型 deepseek-ai/DeepSeek-V3(SiliconFlow 托管)。
 * opt-in:huiyi.kb.chat.impl=siliconflow;api-key 与嵌入共享 huiyi.kb.siliconflow.api-key(application-local.yml gitignore)。
 *
 * 为什么收敛到 SiliconFlow 一个平台:嵌入(SiliconFlowEmbeddingProvider)+ 作答(本类)同平台、同一 key,
 * 部署到 2核2G 小机时全走第三方 API、零本地模型、配置最简。启用后顶替默认 TemplatedChatProvider,RagService 零改动。
 *
 * RAG prompt:system 约束"仅依据资料、无依据说明、标来源" + 命中片段 + 用户问题;temperature=0.2 贴资料少发挥。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "huiyi.kb.chat", name = "impl", havingValue = "siliconflow")
public class SiliconFlowChatProvider implements ChatProvider {

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    public SiliconFlowChatProvider(
            @Value("${huiyi.kb.siliconflow.base-url:https://api.siliconflow.cn}") String baseUrl,
            @Value("${huiyi.kb.siliconflow.api-key:}") String apiKey,
            @Value("${huiyi.kb.siliconflow.chat.model:deepseek-ai/DeepSeek-V3}") String model) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.model = model;
        log.info("SiliconFlow chat provider enabled: base={} model={}", this.baseUrl, model);
    }

    @Override
    public String answer(String query, List<String> passages, List<ChatTurn> history) {
        return answer(query, passages, null, history);
    }

    /**
     * 带前置声明的作答。preamble(实时规模等系统注入)放在【资料】编号体系之外:
     * 资料 [1..n] 与调用方的来源列表一一对应(修「答案标 [1] 来源却是另一条」的引用错位),
     * preamble 明确告知不得为其标注 [n]。
     */
    @Override
    public String answer(String query, List<String> passages, String preamble, List<ChatTurn> history) {
        if (apiKey == null || apiKey.isBlank()) {
            return "未配置 SiliconFlow API Key(请检查 application-local.yml 的 huiyi.kb.siliconflow.api-key)。";
        }
        // 三分支判断,堵两类退化:① 垃圾话/无关输入也照搬资料复述;② 把"正经但知识库无数据"的问题误判成越界拒答。
        // 关键:拒答句「不在…服务范围」只用于①非业务问题(玩梗/脏话/闲聊);正经问题若资料答不了,走②「暂无该数据」,
        // 措辞刻意不同——使 KbRefusalDetector 只把垃圾话判越界,不给"哪个药库存最低"这类正经问题误打标记。temperature=0.2。
        StringBuilder ctx = new StringBuilder()
                .append("你是慧医云知识库助手。按下面两步判断后作答:\n")
                .append("① 用户输入是否为一个【清晰的业务问题】(关于药品/用药、政策、必备材料、药企、机构、库存、业务流程等)?")
                .append("若不是(闲聊、感叹、脏话、玩笑、玩梗、与医疗/业务明显无关),只回一句:")
                .append("「该内容不在知识库服务范围,请提出与药品、政策、必备材料或药企/机构相关的具体问题」,")
                .append("不复述资料、不改写此句;此句仅用于这类输入。\n")
                .append("② 若是清晰业务问题,再看【资料】能否回答:")
                .append("能答则依据资料简明作答,必须把资料中的关键信息(数字、时间、药品名、条款、地址、电话)直接写进答案,")
                .append("不得只写「详见/可参考[n]」而不给内容;")
                .append("引用资料时标注 [n],且 [n] 必须与资料开头的编号严格一致;")
                .append("资料未覆盖处可用通用知识补充,但补充句必须注明「(通用知识,非本平台数据)」且不得标 [n]——")
                .append("[n] 只允许标在确实出自对应资料的内容上,严禁给通用知识或系统注入的数字标 [n];")
                .append("若资料整体不能回答(如实时库存数、某网点营业额等平台动态数据资料里没有),如实说「知识库暂无该数据」且不标注任何 [n],")
                .append("可一句话引导去对应业务页面,不要复述无关资料、不要使用①里的拒答句。\n")
                .append("不得编造具体平台数据(库存数、某网点/机构详情等)。回答简短不啰嗦。\n\n【资料】\n");
        if (passages == null || passages.isEmpty()) {
            ctx.append("(无相关资料)");
        } else {
            for (int i = 0; i < passages.size(); i++) {
                ctx.append('[').append(i + 1).append("] ").append(passages.get(i)).append('\n');
            }
        }
        if (preamble != null && !preamble.isBlank()) {
            ctx.append("\n【系统注入·权威数据(非资料,不占编号;引用该块内容时标注「(实时数据)」,严禁标 [n])】\n").append(preamble).append('\n');
        }
        return callLlm(ctx.toString(), query, history, 0.2, 1024);
    }

    /** 双能力回退:本地 0 命中时,用模型通用知识作答;约束其不臆造具体平台数据。temperature=0.5 略放开。 */
    @Override
    public String answerGeneral(String query, List<ChatTurn> history) {
        if (apiKey == null || apiKey.isBlank()) {
            return "未配置 SiliconFlow API Key(无法提供通用知识作答)。";
        }
        String sys = "你是慧医云助手。本地知识库未检索到相关资料。按下面判断:"
                + "① 用户输入若不是清晰业务问题(闲聊、脏话、玩笑、玩梗、与医疗/业务无关),只回一句「该内容不在知识库服务范围,请提出与药品、政策、必备材料或药企/机构相关的具体问题」;"
                + "② 若是清晰业务问题,用通用知识尽量回答;但涉及本平台专属数据(具体库存、某网点/机构/药企详情、营业额等)通用知识无从得知,如实说「我暂无该数据」并引导去对应业务页面,不要编造。"
                + "回答简短不啰嗦。";
        return callLlm(sys, query, history, 0.5, 1024);
    }

    /**
     * 多轮指代消解:结合历史把追问改写成独立完整的检索用问题(嵌入模型无上下文,不改写会召回错文档)。
     * 尽力而为:任何失败(网络/解析/空结果)都回退原句,不抛异常——改写失败不能拖垮整次问答。
     * 输出控制:max_tokens=64、temperature=0,只要一句改写;模型若啰嗦加了解释,取首行兜底。
     */
    @Override
    public String rewrite(String query, List<ChatTurn> history) {
        if (query == null || query.isBlank() || history == null || history.isEmpty()) {
            return query;
        }
        if (apiKey == null || apiKey.isBlank()) {
            return query;
        }
        String sys = "把用户的最新提问改写成一个独立、完整、无代词的问题,用于知识库检索:"
                + "结合对话历史消解「它/他/她/这个/那个/上面/刚才」等代词与省略成分,补全主语宾语;"
                + "只输出改写后的问题本身,不要任何解释、引号或标点以外的内容;"
                + "若最新提问本身已完整(无代词无省略),原样输出它。";
        try {
            String out = callLlm(sys, query, history, 0, 64);
            if (out == null) return query;
            String r = out.trim();
            int nl = r.indexOf('\n');
            if (nl > 0) r = r.substring(0, nl);              // 模型多嘴时取首行
            r = r.replaceAll("^[「\"'『]+|[」\"'』]+$", "");  // 去包裹引号
            return r.isBlank() ? query : r;
        } catch (Exception e) {
            log.warn("query rewrite failed, fallback to raw: {}", e.getMessage());
            return query;
        }
    }

    /** 统一的 chat/completions 调用:answer(贴资料)与 answerGeneral(通用知识)共用,只差 system prompt 与 temperature。
     *  maxTokens 可控:作答 1024;rewrite 只需一句改写,64 即够(短输出=低延迟,多轮追问不拖慢作答)。
     *  history(多轮记忆)按原顺序注入 system 之后、当前问题之前,使"它/上面的"等追问能结合上文消解指代。
     *  <p>调用失败(网络/HTTP/解析)抛 {@link KbUnavailableException}——作答不可用是异常,不是答案;
     *  由 RagService 走 error 分支提示重试,避免把「Connection reset」这类文本当成答案挂在「通用知识」标签下。 */
    private String callLlm(String systemPrompt, String query, List<ChatTurn> history, double temperature, int maxTokens) {
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", model);
            ArrayNode messages = body.putArray("messages");
            ObjectNode sys = messages.addObject();
            sys.put("role", "system");
            sys.put("content", systemPrompt);
            // 多轮记忆:历史轮次按原顺序注入(system 之后、当前问题之前)。只接受 user/assistant 两种角色,防异常 role。
            if (history != null) {
                for (ChatTurn t : history) {
                    if (t == null || t.getRole() == null || t.getContent() == null) continue;
                    if (!"user".equals(t.getRole()) && !"assistant".equals(t.getRole())) continue;
                    ObjectNode h = messages.addObject();
                    h.put("role", t.getRole());
                    h.put("content", t.getContent());
                }
            }
            ObjectNode usr = messages.addObject();
            usr.put("role", "user");
            usr.put("content", query == null ? "" : query);
            body.put("temperature", temperature);
            body.put("max_tokens", maxTokens);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/v1/chat/completions"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (resp.statusCode() / 100 != 2) {
                log.warn("siliconflow chat non-2xx {}: {}", resp.statusCode(), resp.body());
                throw new KbUnavailableException("SiliconFlow 调用失败(HTTP " + resp.statusCode() + "),请检查 key / 额度 / 网络。");
            }
            JsonNode content = mapper.readTree(resp.body()).path("choices").path(0).path("message").path("content");
            log.info("siliconflow chat ok model={} temp={} q='{}'", model, temperature, abbrev(query, 40));
            return content.isMissingNode() ? "(SiliconFlow 返回为空)" : content.asText();
        } catch (KbUnavailableException e) {
            throw e;   // 自己抛的服务不可用,原样上抛,不被下面的 catch(Exception) 吞掉
        } catch (Exception e) {
            log.warn("siliconflow chat error: {}", e.getMessage());
            throw new KbUnavailableException("SiliconFlow 网络异常:" + e.getMessage(), e);
        }
    }

    @Override
    public String name() {
        return "siliconflow-" + model;
    }

    private static String abbrev(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
