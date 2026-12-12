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
}
