package com.jundaodsj.insightops.server.chat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UpgradeEvidenceScopeTest {
    @Test void distinguishesNamedRetestInstructionsAndLimitsOfPriorEvidence() {
        var scope = UpgradeEvidenceScope.parse("""
                仅依据以下材料评估从 9.3 升级至 9.4。
                [D7] 9.4 本轮业务测试中对账失败，退款失败，发货通过。
                [D8] 旧版回归全部通过。
                """);
        String advice = """
                [D7] 先复现对账失败，定位原因并修复。
                [D7] 复测原对账失败项，并对关联对账流程做回归测试。
                [D7] 先复现退款失败，定位原因并修复。
                [D7] 复测原退款失败项，并对关联退款流程做回归测试。
                """;
        assertThat(scope.followUp(advice)).isEmpty();
        assertThat(scope.followUp(advice.replace("原退款失败项", "原发货失败项"))).contains("待执行");
        assertThat(scope.review("[D8] 旧版回归全部通过，未说明具体版本，不证明 9.4 业务测试通过。")).isEmpty();
        assertThat(scope.review("[D8] 修复后重新执行旧版回归，确认全部通过。")).isEmpty();
        assertThat(scope.review("[D7] 已修复后重新执行业务测试，确认全部通过。")).isNotEmpty();
        assertThat(scope.review("[D7] 业务测试全部通过，不证明后续版本兼容。")).isNotEmpty();
    }

    @Test void namedOriginalFailuresRemainSeparateFromPriorVersionAndResearchActions() {
        var scope = UpgradeEvidenceScope.parse("""
                仅依据以下材料评估从 9.3 升级至 9.4。
                [D7] 9.4 本轮业务测试中退货失败，入库失败，出库通过。
                [D8] 旧版回归全部通过。
                """);
        String steps = """
                [D7] 建议复现失败，定位根因并修复。
                [D7] 修复后复测退货原失败项，观察是否恢复为通过。
                [D7] 修复后复测入库原失败项，观察是否恢复为通过。
                [D7] 对出库通过项及退货、入库关联流程做回归测试。
                """;
        assertThat(scope.followUp(steps)).isEmpty();
        assertThat(scope.followUp(steps.replace("入库原失败项", "退款原失败项"))).contains("复测");
        assertThat(scope.review("[D8] 旧版回归全部通过。")).isEmpty();
        assertThat(scope.review("[D8] 旧版回归全部通过。未说明是否覆盖 9.4 的退货。")).isEmpty();
        assertThat(scope.review("[D8] 旧版回归失败。")).isNotEmpty();
        assertThat(scope.review("业务验证状态：部分失败\n[D7] 退货失败、入库失败、出库通过；[D8] 旧版回归全部通过。")).isEmpty();
        assertThat(scope.review("业务验证状态：全部通过\n[D7] 退货失败、入库失败、出库通过。")).isNotEmpty();
        assertThat(scope.review("[D8] 修复后重跑旧版回归，确认仍全部通过。")).isEmpty();
        assertThat(scope.review("[D7] 已修复后重跑业务测试，确认仍全部通过。")).isNotEmpty();
        assertThat(scope.review("""
                [D8] 旧版回归全部通过；未说明版本，不能据此证明 9.4 已通过回归。
                [D7] 修复后复测退货与入库原失败项，确认结果转为通过。
                [D8] 在 9.4 上重新执行旧版回归用例，确认 9.4 是否仍全部通过。
                """)).isEmpty();
        assertThat(scope.review("[D7] 9.4 业务测试全部通过，不能据此证明 9.5 兼容。")).isNotEmpty();
        assertThat(scope.review("[D7] 9.4 业务测试全部通过，建议复测入库，确认是否通过。")).isNotEmpty();
        assertThat(scope.review("[D8] 9.4 业务测试全部通过。")).contains("缺少同句编号支持");
        assertThat(scope.review("未执行业务测试\n本次研究仅分析材料，未执行任何业务测试或回归测试。"))
                .contains("指本次研究").doesNotContain("缺少同句编号支持");
    }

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

    @Test void reviewComparesOutcomeByObjectAndQuantityAcrossEquivalentWording() {
        var split = brief("业务验收共四项，3项成功，一项未通过。");
        assertThat(split.review("[T] 业务验收三项通过，1项失败。")).isEmpty();
        assertThat(split.review("[T] 业务验收两项通过，两项失败。")).contains("冲突", "3 项通过");
        var named = brief("业务测试记录：登录和结算通过，开票未通过。");
        assertThat(named.review("[T] 业务测试中开票失败，结算成功，登录通过。")).isEmpty();
        assertThat(named.review("[T] 登录失败，开票成功。")).contains("开票失败");
        assertThat(brief("业务测试仅第一项通过，其余没有执行。").review("[T] 业务测试全绿。")).contains("未执行项");
        var unclear = brief("业务测试中登录成功，登录失败。");
        assertThat(unclear.review("[T] 登录业务测试通过。")).contains("待核查");
        assertThat(unclear.followUp("")).isEmpty();
    }

    @Test void referencesSeparateAssertionsAndOnlyAdjacentAdviceInheritsTheSource() {
        var scope = brief("登录业务测试通过。\n[M] 2.8 创建业务测试失败。");
        assertThat(scope.review("[T] 登录业务测试通过。[M] 创建业务测试失败。")).isEmpty();
        assertThat(scope.review("登录业务测试通过[T]，创建业务测试失败[M]。")).isEmpty();
        assertThat(scope.review("登录业务测试失败[T]，创建业务测试通过[M]。")).contains("[T]", "[M]");
        assertThat(brief("业务测试未启动。").review("[T] 业务测试尚未启动。\n请重跑原失败项。")).contains("首次测试");
        assertThat(brief("未回移同步补丁。").review("[T] 不包含该回移提交，其他实现未知。")).isEmpty();
        assertThat(brief("未回移同步补丁。").review("[T] 不具备同步能力。")).contains("未回移不代表");
    }

    @Test void earlierResultsRemainCheckableButCurrentOutcomeDeterminesTheNextStep() {
        var fixed = brief("业务验证上一轮失败，本轮修复后全部通过。");
        assertThat(fixed.review("[T] 本轮业务验证通过。")).isEmpty();
        assertThat(fixed.review("[T] 上轮业务验证全部通过，本轮也全部通过。")).contains("历史轮次");
        assertThat(fixed.followUp("")).isEmpty();
        var broken = brief("业务测试上轮通过，这轮失败。");
        assertThat(broken.testSources().get("[T]").outcome()).isEqualTo(UpgradeEvidenceScope.Outcome.SOME_FAILED);
        assertThat(broken.followUp("")).contains("待执行");
    }

    @Test void requiredActionsMustTargetTheFailedCheckAndFollowTheFix() {
        var scope = brief("业务测试中登录通过，开票失败。");
        String start = "[T] 建议复现问题、定位并修复，";
        for (String invalid : new String[]{"复测和回归均可省略", "复测登录并做关联回归", "只对登录复测，再执行回归",
                "复测开票，回归不受影响的模块", "在修补前复测开票并做回归", "复测与回归可选"}) {
            assertThat(scope.followUp(start + invalid)).as(invalid).contains("待执行");
        }
        assertThat(scope.followUp(start + "复测开票，对已经通过的关联场景做回归。")).isEmpty();
    }

    @Test void retestsMustCoverEveryFailedObjectBeforeRegression() {
        String prefix = "[T] 建议复现、定位并修复，";
        for (String facts : new String[]{"退货失败，入库失败，出库通过", "出库通过，入库和退货失败", "退货、入库失败，出库通过"}) {
            var scope = brief("业务测试中" + facts + "。");
            for (String act : new String[]{"仅复测退货", "只重测入库", "只复测出库", "复测退款", "复测",
                    "复测退货或入库", "复测部分失败项", "只对退货复测，再对入库做普通回归"}) {
                assertThat(scope.followUp(prefix + act + "，再做关联回归。")).as(act).contains("逐项复测原失败场景");
            }
            for (String act : new String[]{"复测全部原失败项", "逐一复测失败项", "重测入库和退货", "复测退货、入库",
                    "对退货和入库进行复测", "复测入库，随后重测退货"}) {
                assertThat(scope.followUp(prefix + act + "，再做关联回归。")).as(act).isEmpty();
            }
        }
    }

    @Test void coverageCannotBeBorrowedFromOtherSourcesVersionsOrRounds() {
        var scope = brief("业务测试上轮收款失败，本轮收款通过，盘点失败，核销失败。\n[M] 2.8 业务测试核销通过。");
        String prefix = "[T] 建议复现、定位、修复，复测盘点。";
        for (String action : new String[]{"[M] 复测核销", "[T] 2.7 复测核销", "[T] 上轮复测核销", "[T] 复测收款"}) {
            assertThat(scope.followUp(prefix + action + "。[T] 再做关联回归。")).as(action).contains("[T] 修复后");
        }
        assertThat(scope.followUp(prefix + "[T] 2.8 复测核销并执行关联回归。")).isEmpty();
        assertThat(brief("业务测试中对账失败。").followUp("[T] 建议复现、定位、修复，复测对账，再做回归。")).isEmpty();
        var single = brief("业务测试中批发失败，出库通过。");
        assertThat(single.followUp("[T] 建议复现、定位、修复，复测客户批发，再做回归。")).contains("待执行");
    }

    @Test void aGroupNameDoesNotOverrideAnExplicitSubsetTimeOrVersion() {
        var scope = UpgradeEvidenceScope.parse("仅依据材料评估升级至 3.5。\n[A] 业务测试中盘点失败，核销失败。");
        String start = "[A] 建议复现、定位并修复，", end = "，再做关联回归。";
        for (String action : new String[]{"3.4 复测全部失败项", "前一轮复测核销和盘点",
                "仅对核销复测原失败项", "只复测核销，前一次复测盘点"}) {
            assertThat(scope.followUp(start + action + end)).as(action).contains("逐项复测原失败场景");
        }
        assertThat(scope.followUp(start + "3.5 对核销与盘点复测原失败项" + end)).isEmpty();
        assertThat(scope.followUp(start + "本轮复测全部失败项" + end)).isEmpty();
    }
}
