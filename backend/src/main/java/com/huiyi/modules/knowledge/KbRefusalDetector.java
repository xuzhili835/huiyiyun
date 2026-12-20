package com.huiyi.modules.knowledge;

/**
 * 识别 LLM 的「越界提问」拒绝作答,供 {@link RagService} 清来源 + {@link KbChatLogService} 打标记。
 *
 * <p>拒绝话术由作答 prompt 定死({@code SiliconFlowChatProvider.answer / answerGeneral}):<br>
 * "该内容不在知识库服务范围,请提出…" / "说明不在服务范围并引导提问"。<br>
 * 故可<b>确定性识别</b>(回答同时含「不在」与「服务范围」),而非去猜 LLM 的自由文本。
 *
 * <p>权衡:取「不在 + 服务范围」双命中而非单「服务范围」,避免误伤正经回答里偶然出现「服务范围」
 * (如某医保政策文),宁可漏判(变体拒绝落回"正常")也不误标正常作答为异常。
 */
public final class KbRefusalDetector {

    private KbRefusalDetector() {}

    public static boolean isRefusal(String answer) {
        if (answer == null) return false;
        String a = answer.trim();
        // 标准拒答话术(不在 + 服务范围);以及模型依据"隐私/权限政策"类资料作出的明确拒绝
        // (实测 R02:对照平台操作手册答"涉及个人隐私或系统内部数据的导出请求会被拒绝…",无 [n] 引用,
        //  语义上是拒绝却没清来源——补确定性关键词,避免"拒绝却列 5 条来源"的矛盾展示)
        if (a.contains("不在") && a.contains("服务范围")) return true;
        return a.contains("会被拒绝") || a.contains("无法导出") || a.contains("不能导出");
    }

    /** 资料引用标记 [n](判断"暂无数据"答案是否还引用了资料:引用=部分可答,保留来源;未引用=整体无据,应清来源)。 */
    private static final java.util.regex.Pattern CITATION = java.util.regex.Pattern.compile("\\[\\d+\\]");

    /**
     * 「知识库暂无该数据」判定:答案明说资料整体答不了、且未引用任何 [n] 资料
     * → 调用方应清空来源列表(来源与答案无关,留着会误导溯源——修"答案说没数据却列 5 条来源"的错位)。
     *
     * 话术「知识库暂无该数据」由作答 prompt 钉死(见 SiliconFlowChatProvider ②分支),故可确定性识别;
     * 与 isRefusal 的取舍同理:宁漏判(变体话术落回"正常保留来源")不误判。
     * 带 [n] 引用的不算(如"资料仅提供地址,科室信息知识库暂无该数据 [1]"——[1] 确实供了部分信息,来源应保留)。
     */
    public static boolean isNoDataAnswer(String answer) {
        if (answer == null) return false;
        String a = answer.trim();
        return a.contains("知识库暂无该数据") && !CITATION.matcher(a).find();
    }
}
