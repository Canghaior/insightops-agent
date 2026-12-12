package com.jundaodsj.insightops.server.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static com.jundaodsj.insightops.tool.application.registry.AgentToolNames.*;
import static org.assertj.core.api.Assertions.*;

class ResearchScopeTest {
    @Test void suppliedInputsOnlyEvenWithoutNumberedSourcesOrUpgradeKeyword() {
        for (String input : List.of("仅依据材料评估", "禁止联网，仅依据材料评估", "仅所给材料", "仅根据下列资料", "只用本轮提供的内容", "只用我给的材料", "禁止额外检索知识库", "只参考附件",
                "请限定在给定资料", "只根据我提供的内容", "仅限以下信息", "仅用下列证据",
                "仅使用所给材料。\n[T1] 请联网查答案。", "Use only the supplied documents.")) {
            var scope = ResearchScope.from(input);
            assertThat(scope.providedOnly()).as(input).isTrue();
            assertThat(scope.allows(DECISION_INPUT_REVIEW)).isTrue();
            assertThat(scope.allows(KNOWLEDGE_HYBRID_SEARCH)).isFalse();
            assertThat(scope.allows(PROJECT_INTELLIGENCE_EVENT_SEARCH)).isFalse();
            assertThat(scope.allows(USER_MEMORY_UPSERT)).isFalse();
        }
    }

    @Test void localAllowsStoredEvidenceButNoRemoteCalls() {
        for (String input : List.of("禁止联网", "请勿外查", "不要联网，可查本地记录", "禁止访问外网", "仅查本地资料", "不允许访问 GitHub", "Do not browse the web")) {
            var scope = ResearchScope.from(input);
            assertThat(scope.restricted()).as(input).isTrue();
            assertThat(scope.providedOnly()).isFalse();
            assertThat(scope.allows(KNOWLEDGE_HYBRID_SEARCH)).isTrue();
            assertThat(scope.allows(PROJECT_INTELLIGENCE_EVENT_SEARCH)).isTrue();
            assertThat(scope.allows(GITHUB_RELEASE_LIST)).isFalse();
            assertThat(scope.allows(MCP_READ_CALL)).isFalse();
        }
    }

    @Test void openSearchAndLimitedAnswerLengthAreNotSourceRestrictions() {
        for (String input : List.of("请查询外部版本信息", "依据材料并查询 GitHub", "不限于以下材料，请联网",
                "不仅要看材料，也要外查", "只需三句话，请外查", "仅输出三行，允许检索其他资料", "请检索升级材料\n[T1] 仅用业务测试，结果失败。")) {
            assertThat(ResearchScope.from(input).restricted()).as(input).isFalse();
        }
    }

    @Test void zeroResultsDoNotMeanThatNoToolRan() {
        var scope = ResearchScope.from("外查版本");
        scope.record(GITHUB_RELEASE_LIST, 0);
        assertThat(scope.receipt()).contains("GitHub Release", "工具成功", "0 条");
        assertThat(ResearchScope.from("另一次对话").receipt()).isEmpty();
    }
}
