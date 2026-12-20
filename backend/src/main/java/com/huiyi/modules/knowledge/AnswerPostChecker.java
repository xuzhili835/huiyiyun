package com.huiyi.modules.knowledge;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 确定性答案后校验（零额外 LLM 调用、毫秒级）：
 * <ol>
 *   <li><b>引用编号越界清洗</b>：答案里的 [n] 必须落在 sources 的 1..M 范围内；越界标记直接从正文剔除并记 issue
 *       （防模型编造不存在的出处）。</li>
 *   <li><b>无引用结论标记</b>：有来源却一个 [n] 都没标的实质性回答 → 记 uncited_answer。</li>
 *   <li><b>数字溯源比对</b>：答案中的数字 token 必须能在它引用的资料片段（无引用则全部片段+实时数据前缀）里找到原样文本，
 *       找不到的记入 unverifiedNumbers 并在答案末尾追加"以原文为准"的软提示（防剂量/金额/日期类幻觉数字）。</li>
 * </ol>
 * 它只做确定性检查与标记，不改写答案正文（除剔除非法引用编号与追加提示行）。
 */
public final class AnswerPostChecker {

    private static final Pattern CITATION = Pattern.compile("\\[(\\d+)]");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");

    private AnswerPostChecker() {}

    public static Result check(String answer, List<String> passages, String livePreamble) {
        Result res = new Result();
        List<String> issues = new ArrayList<>();
        List<String> unverified = new ArrayList<>();
        res.setIssues(issues);
        res.setUnverifiedNumbers(unverified);
        if (answer == null) {
            res.setCleanedAnswer("");
            return res;
        }
        int sourceCount = passages == null ? 0 : passages.size();

        // ① 引用编号校验：合法的保留，越界的从正文删掉
        Set<Integer> cited = new LinkedHashSet<>();
        Matcher m = CITATION.matcher(answer);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            int n = Integer.parseInt(m.group(1));
            if (n >= 1 && n <= sourceCount) {
                cited.add(n);
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
            } else {
                issues.add("citation_out_of_range:" + n);
                m.appendReplacement(sb, "");
            }
        }
        m.appendTail(sb);
        String cleaned = sb.toString();
        if (!issues.isEmpty()) {
            cleaned = cleaned.replaceAll(" {2,}", " ").strip();
        }

        // ② 无引用结论标记:有资料却一个 [n] 都没标。注入了实时数据时不适用——
        //    实时数据走 preamble(编号体系之外)或直接列业务数字,不需要 [n] 引用。
        if (sourceCount > 0 && cited.isEmpty() && (livePreamble == null || livePreamble.isBlank())) {
            issues.add("uncited_answer");
        }

        // ③ 数字溯源：优先只用被引用片段作为依据；没有引用号时用全部片段 + 实时数据前缀
        StringBuilder corpus = new StringBuilder();
        if (!cited.isEmpty()) {
            for (int idx : cited) {
                corpus.append(passages.get(idx - 1)).append('\n');
            }
        } else if (passages != null) {
            for (String p : passages) {
                corpus.append(p).append('\n');
            }
        }
        if (livePreamble != null && !livePreamble.isBlank()) {
            corpus.append(livePreamble);
        }
        String corpusText = corpus.toString();
        String noCite = cleaned.replaceAll("\\[\\d+]", " ");
        Matcher nm = NUMBER.matcher(noCite);
        Set<String> missing = new LinkedHashSet<>();
        while (nm.find()) {
            String token = nm.group();
            if (!corpusText.contains(token)) {
                missing.add(token);
            }
        }
        if (!missing.isEmpty()) {
            unverified.addAll(missing);
            issues.add("number_not_in_source");
            cleaned = cleaned + "\n(注：答案中部分数字未在引用资料中直接找到依据，请以原文为准)";
        }
        res.setCleanedAnswer(cleaned);
        return res;
    }

    /** 后校验结果：cleanedAnswer=清洗后的答案；issues/unverifiedNumbers 供响应与日志观测。 */
    public static class Result {
        private String cleanedAnswer;
        private List<String> issues;
        private List<String> unverifiedNumbers;

        public String getCleanedAnswer() { return cleanedAnswer; }
        public void setCleanedAnswer(String cleanedAnswer) { this.cleanedAnswer = cleanedAnswer; }
        public List<String> getIssues() { return issues; }
        public void setIssues(List<String> issues) { this.issues = issues; }
        public List<String> getUnverifiedNumbers() { return unverifiedNumbers; }
        public void setUnverifiedNumbers(List<String> unverifiedNumbers) { this.unverifiedNumbers = unverifiedNumbers; }
    }
}
