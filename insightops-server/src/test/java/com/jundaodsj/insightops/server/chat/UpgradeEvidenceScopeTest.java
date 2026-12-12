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
}
