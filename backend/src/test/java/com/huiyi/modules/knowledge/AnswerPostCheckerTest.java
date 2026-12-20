package com.huiyi.modules.knowledge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 确定性后校验测试:引用越界剔除 / 无引用标记 / 数字溯源比对(零 LLM 调用)。 */
class AnswerPostCheckerTest {

    @Test
    void groundedAnswerPasses() {
        AnswerPostChecker.Result r = AnswerPostChecker.check(
                "阿莫西林胶囊规格为 0.25g[1]，每日服用 3 次。",
                List.of("阿莫西林胶囊，规格0.25g，每日3次，饭后服用。"),
                null);
        assertTrue(r.getIssues().isEmpty());
        assertEquals("阿莫西林胶囊规格为 0.25g[1]，每日服用 3 次。", r.getCleanedAnswer());
    }

    @Test
    void outOfRangeCitationStripped() {
        AnswerPostChecker.Result r = AnswerPostChecker.check(
                "详见资料[1][5]。", List.of("某药品说明书正文。"), null);
        assertEquals("详见资料[1]。", r.getCleanedAnswer());
        assertTrue(r.getIssues().contains("citation_out_of_range:5"));
    }

    @Test
    void uncitedAnswerFlagged() {
        AnswerPostChecker.Result r = AnswerPostChecker.check(
                "这是一个没有任何引用编号的回答。", List.of("某药品说明书正文。"), null);
        assertTrue(r.getIssues().contains("uncited_answer"));
    }

    @Test
    void hallucinatedNumberFlaggedAndDisclaimed() {
        AnswerPostChecker.Result r = AnswerPostChecker.check(
                "该药每日服用 999 毫克[1]。", List.of("该药每日服用 3 次，每次 2 片。"), null);
        assertTrue(r.getIssues().contains("number_not_in_source"));
        assertTrue(r.getUnverifiedNumbers().contains("999"));
        assertTrue(r.getCleanedAnswer().contains("请以原文为准"));
    }

    @Test
    void numberFromLivePreambleAccepted() {
        AnswerPostChecker.Result r = AnswerPostChecker.check(
                "平台当前共有 128 家接入企业[1]。", List.of("平台接入企业需具备药品经营许可证。"),
                "实时统计：接入企业 128 家。");
        assertFalse(r.getIssues().contains("number_not_in_source"));
    }

    @Test
    void numberOnlyGroundedInCitedPassage() {
        // 数字出现在未引用的 [2] 资料里,但答案只引了 [1] → 仍算未溯源
        AnswerPostChecker.Result r = AnswerPostChecker.check(
                "有效期为 36 个月[1]。",
                List.of("包装规格：每盒 24 粒。", "有效期：36 个月。"), null);
        assertTrue(r.getUnverifiedNumbers().contains("36"));
    }

    @Test
    void liveDataAnswerDoesNotNeedCitation() {
        AnswerPostChecker.Result r = AnswerPostChecker.check(
                "平台当前共有 128 家接入企业。", List.of("平台接入企业需具备药品经营许可证。"),
                "实时统计：接入企业 128 家。");
        assertFalse(r.getIssues().contains("uncited_answer"));
        assertTrue(r.getIssues().isEmpty());
    }

    @Test
    void nullAnswerSafe() {
        AnswerPostChecker.Result r = AnswerPostChecker.check(null, List.of("x"), null);
        assertEquals("", r.getCleanedAnswer());
        assertTrue(r.getIssues().isEmpty());
    }
}
