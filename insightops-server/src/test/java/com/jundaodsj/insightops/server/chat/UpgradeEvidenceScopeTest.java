package com.jundaodsj.insightops.server.chat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UpgradeEvidenceScopeTest {
    @Test
    void missingHistoryAndExplicitExclusionCannotProveNonExecutionOrAbsence() {
        var scope = UpgradeEvidenceScope.parse("仅按材料评估升级，业务测试情况？\n[A4] 搜索修复未回移。\n[B5] 工单关闭");
        assertThat(scope.guidance()).contains("未知");
        assertThat(scope.review("[A4] 未回移，因此不包含搜索修复。\n未执行业务测试"))
                .contains("未回移不代表", "业务测试情况未知");
        assertThat(scope.review("[A4] 未回移。\n业务测试情况未知\n本次研究未执行业务测试")).isEmpty();
    }

    @Test
    void requiresTestRecordsAndRealLabels() {
        for (String fact : new String[]{"未执行业务测试", "业务测试全部失败", "业务测试一项通过，一项失败"}) {
            var scope = UpgradeEvidenceScope.parse("仅依据给定材料评估升级\n[A1] 发布版本\n[T2] " + fact);
            assertThat(scope.review("[T2] " + fact)).isEmpty();
            assertThat(scope.review("[A1] " + fact)).contains("缺少同句编号支持");
            assertThat(scope.review("[T3] " + fact)).contains("不在本题编号中");
        }
    }

    @Test
    void acceptsCitedBreakdownBelowAStatusButNotAnOppositeStatus() {
        var scope = UpgradeEvidenceScope.parse("仅按材料评估升级\n[S1] 两项业务测试均失败");
        assertThat(scope.review("- 已执行业务测试\n\n- [S1] 两项业务测试均失败")).isEmpty();
        assertThat(scope.review("未执行业务测试\n[S1] 两项业务测试均失败")).contains("核对");
    }

    @Test
    void leavesOpenResearchAlone() {
        assertThat(UpgradeEvidenceScope.parse("检索升级信息\n[A1] 文档").guidance()).isEmpty();
        assertThat(UpgradeEvidenceScope.parse(null).review("未执行业务测试")).isEmpty();
    }

    @Test
    void evidencePolarityComesFromSourceEvenIfTheAnswerQuotesItIncorrectly() {
        var scope = UpgradeEvidenceScope.parse("仅用以下材料评估升级\n[T1] 两项业务测试均已执行，其中一项未通过。");
        assertThat(scope.review("已执行业务测试\n[T1] 两项业务测试均已执行，其中一项未通过。")).isEmpty();
        assertThat(scope.review("未执行业务测试\n[T1] 两项业务测试均已执行，其中一项未通过。")).contains("冲突");
        assertThat(scope.review("[T1] 未执行业务测试。")).contains("冲突");
        var missing = UpgradeEvidenceScope.parse("只根据下列资料评估升级\n[T2] 未提供业务测试记录。");
        assertThat(missing.review("未执行业务测试\n[T2] 未提供业务测试记录。")).contains("未知");
        assertThat(missing.review("[T2] 业务测试情况未知。")).isEmpty();
        assertThat(missing.followUp("声称有失败")).isEmpty();
    }

    @Test
    void closedSynonymsDoNotTurnOpenSearchOrUnitTestsIntoBusinessRecords() {
        for (String phrase : new String[]{"只参考", "仅使用", "仅限以下", "只依据", "仅用", "仅按", "不要联网"}) {
            var scope = UpgradeEvidenceScope.parse(phrase + "材料评估升级\n[J4] 仅单元测试失败。\n[J5] 明确排除回移。");
            assertThat(scope.review("[J4] 已执行业务测试。")).contains("未知");
            assertThat(scope.review("[J5] 不包含修复。")).contains("未回移不代表");
            assertThat(scope.followUp("")).isEmpty();
        }
        var open = UpgradeEvidenceScope.parse("检索资料评估升级\n[T3] 仅用业务测试，结果失败。");
        assertThat(open.review("未执行业务测试")).isEmpty();
        assertThat(open.followUp("")).isEmpty();
    }

    @Test
    void anOldFailureCannotJustifyTargetVersionClaimsOrAdvice() {
        var scope = UpgradeEvidenceScope.parse("仅依据材料评估从 3.0 升级到 3.1\n[T1] 3.0 业务测试失败。");
        assertThat(scope.review("[T1] 3.1 已执行业务测试。")).contains("版本不符");
        assertThat(scope.review("已执行业务测试\n[T1] 3.0 业务测试失败。")).contains("版本不符");
        assertThat(scope.review("[T1] 3.0 业务测试失败。\n目标版本业务测试情况未知。")).isEmpty();
        assertThat(scope.followUp("")).isEmpty();
    }

    @Test
    void mixedAndFailedResultsGetOrderedSourceBoundRecommendationsOnlyOnce() {
        for (String outcome : new String[]{"均失败", "一项成功，一项未通过"}) {
            var scope = UpgradeEvidenceScope.parse("仅基于材料评估升级至 3.1\n[T2] 3.1 两项业务测试" + outcome + "。");
            String advice = scope.followUp("[T2] 建议直接复测。");
            assertThat(advice).containsSubsequence("待执行", "[T2]", "复现", "定位", "修复", "复测原失败", "回归测试");
            assertThat(scope.followUp(advice)).isEmpty();
        }
    }


    @Test
    void distinguishesOtherChecksAndNoFailuresFromFailedBusinessTests() {
        var scope = UpgradeEvidenceScope.parse("仅依据下列材料评估升级至 2.0\n"
                + "[T1] 2.0 编译通过，业务测试未执行。\n[T2] 2.0 业务测试已执行，无失败。");
        assertThat(scope.review("[T1] 2.0 业务测试未执行。")).isEmpty();
        assertThat(scope.review("[T1] 2.0 已执行业务测试。")).contains("冲突");
        assertThat(scope.followUp("")).isEmpty();
        var ambiguous = UpgradeEvidenceScope.parse("仅依据材料评估升级至 2.0\n[T3] 1.0 业务测试失败，2.0 无执行记录。");
        assertThat(ambiguous.review("[T3] 2.0 已执行业务测试。")).contains("未知");
        assertThat(ambiguous.followUp("")).isEmpty();
    }

    private static UpgradeEvidenceScope brief(String fact) {
        return UpgradeEvidenceScope.parse("仅依据材料评估从 2.7 升级至 2.8\n[T] 2.8 " + fact);
    }

    @Test void outcomesAreIndependentFromExecution() {
        var mixed = brief("两项业务测试一项通过，另一项未通过。");
        assertThat(mixed.review("[T] 业务测试全部通过，建议发布。")).contains("[T]", "既有通过也有失败");
        assertThat(mixed.review("[T] 业务测试全部失败。")).contains("冲突");
        assertThat(mixed.review("[T] 业务测试已执行。")).isEmpty();
        assertThat(mixed.review("业务验证状态：\n部分通过\n[T] 两项业务测试一过一败。")).isEmpty();
        assertThat(brief("业务测试全部通过。").review("[T] 业务测试一项通过，一项失败。")).contains("冲突");
        assertThat(brief("业务测试已执行。").review("[T] 业务测试均通过。")).contains("结果未注明");
    }

    @Test void distinguishesRecommendationsFromAssertionsInTheSameLine() {
        var missing = brief("没有提供测试记录。");
        assertThat(missing.review("[T] 向项目组索取记录，确认是否实际执行过业务测试。")).isEmpty();
        assertThat(missing.review("[T] 未执行业务测试，建议补测。")).contains("[T]", "未知");
        var known = brief("业务测试尚未开始。");
        assertThat(known.review("[T] 业务测试未执行，建议安排首次测试。")).isEmpty();
        assertThat(known.review("[T] 业务测试未执行，建议直接复测。")).contains("首次测试");
        assertThat(known.review("已执行业务测试。")).contains("标注来源").doesNotContain("未知");
    }

    @Test void headingMayUseOnlyTheImmediatelyFollowingSource() {
        var scope = brief("两项业务测试未通过。");
        assertThat(scope.review("业务验证状态：已执行业务测试\n[T] 两项业务测试未通过。")).isEmpty();
        assertThat(scope.review("业务验证状态：未执行业务测试\n[T] 两项业务测试未通过。")).contains("冲突");
        assertThat(scope.review("业务验证状态：已执行业务测试\n另一个段落\n[T] 两项业务测试未通过。"))
                .contains("缺少同句编号支持");
    }

    @Test void excludingOneBackportDoesNotRuleOutOtherImplementations() {
        for (String verb : new String[]{"明确排除", "明确排除了"}) {
            var scope = brief(verb + "将索引补丁回移到 2.8。");
            assertThat(scope.review("[T] 2.8 不含该功能。")).contains("未回移不代表");
            assertThat(scope.review("[T] 无法断定 2.8 不含该功能。")).isEmpty();
        }
    }

    @Test void historicalAndNegatedStepsDoNotCancelActionableFollowUp() {
        var scope = brief("业务测试失败。");
        for (String prior : new String[]{"无需复现、定位、修复、复测或回归。", "曾复现并定位，修复后复测与回归仍然失败。",
                "上轮进行了复现、定位和修复，复测和回归没有解决问题。", "建议复现、定位并修复，无须复测和回归。"}) {
            assertThat(scope.followUp("[T] " + prior)).containsSubsequence("[T]", "复现", "定位", "修复", "复测原失败", "回归测试");
        }
        assertThat(scope.followUp("[T] 曾经失败，建议复现、定位并修复，复测原失败后做关联回归。")).isEmpty();
        assertThat(scope.followUp("[T] 建议先定位再复现，修复后复测与回归。")).contains("待执行");
    }

    @Test void noNewFailuresAndUnperformedRetestsDoNotReverseEarlierResults() {
        for (String status : new String[]{"没有新增失败项", "未出现新的失败", "无其他失败"}) {
            var scope = brief("业务测试全通过，" + status + "。");
            assertThat(scope.review("[T] 业务测试全部通过。")).isEmpty();
            assertThat(scope.followUp("")).isEmpty();
        }
        var failed = brief("业务测试运行了三项，一项未通过，未执行修复后复测。");
        assertThat(failed.review("[T] 业务测试已执行。")).isEmpty();
        assertThat(failed.followUp("")).contains("复测原失败");
    }
}
