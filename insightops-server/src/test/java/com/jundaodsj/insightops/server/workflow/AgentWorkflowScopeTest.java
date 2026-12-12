package com.jundaodsj.insightops.server.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.agent.application.*;
import com.jundaodsj.insightops.server.chat.*;
import com.jundaodsj.insightops.server.tool.AgentToolResilienceProperties;
import com.jundaodsj.insightops.tool.application.registry.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AgentWorkflowScopeTest {
    private static final String RELEASE = AgentToolNames.GITHUB_RELEASE_LIST;

    @ParameterizedTest
    @CsvSource({"PROVIDED, REUSED, false", "PROVIDED, SUCCEEDED, false", "LOCAL, REUSED, true", "OPEN, SUCCEEDED, true"})
    void checksCachedNodesBeforeReadingOutputsAndBeforeDownstreamReuse(String mode, String status, boolean reuse) {
        var scope = ResearchScope.resolve("核对版本", mode, null);
        var mapper = new ObjectMapper();
        var registry = new AgentToolRegistry(List.of(new AgentToolDefinition(RELEASE, 1, RELEASE, true,
                AgentToolDefinition.AccessLevel.WORKSPACE_MEMBER, AgentToolDefinition.RiskLevel.READ_ONLY,
                AgentToolDefinition.ApprovalPolicy.NOT_REQUIRED, Duration.ofSeconds(2), 1000, List.of(), List.of())));
        var expressions = new AgentWorkflowExpressionService(mapper, registry);
        var graph = """
                {"nodes":[{"id":"old","toolName":"github_release_list","arguments":{}},
                    {"id":"next","toolName":"github_release_list","arguments":{},"dependsOn":["old"]}]}
                """;
        var workflow = mock(AgentWorkflowRunStore.WorkflowRun.class);
        when(workflow.inputJson()).thenReturn("{}");
        when(workflow.graphSpecJson()).thenReturn(graph);
        when(workflow.toolContractFingerprint()).thenReturn(expressions.contractFingerprint(expressions.validateGraph(graph)));
        when(workflow.nodes()).thenReturn(List.of(node("old", status, reuse), node("next", status, true)));
        var graphStore = mock(AgentConditionalGraphStore.class);
        var plans = mock(AgentOrchestrationStore.class);
        when(plans.startRun(any(), any(), any())).thenReturn(new AgentOrchestrationStore.PlanHandle(UUID.randomUUID(), 1));
        when(graphStore.appendGraph(any(), any(), anyInt(), anyInt(), any(), any())).thenAnswer(call -> {
            List<AgentConditionalGraphStore.GraphNodeDraft> wave = call.getArgument(4);
            var planNode = mock(AgentOrchestrationStore.PlanNode.class);
            when(planNode.id()).thenReturn(wave.getFirst().id());
            when(planNode.toolName()).thenReturn(RELEASE);
            return List.of(planNode);
        });
        var dispatcher = mock(AgentToolDispatcher.class);
        var service = new AgentWorkflowFixedGraphService(mock(AgentWorkflowRunStore.class), expressions, graphStore,
                plans, mock(AgentLoopAuditStore.class), dispatcher, registry, mock(AgentCostGovernanceService.class),
                mock(AgentCheckpointService.class), new AgentToolResilienceProperties(), new AgentOrchestrationProperties(), mapper);
        var request = new AgentWorkflowFixedGraphService.Request(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                false, AgentToolDefinition.AccessLevel.WORKSPACE_MEMBER, UUID.randomUUID(), 2, "test", null, scope);
        var result = service.execute(workflow, request, mock(AgentToolDispatcher.ProgressListener.class), () -> true);
        verifyNoInteractions(dispatcher);
        assertThat(result.toolRounds()).isZero();
        if (reuse) {
            assertThat(result.systemPromptAppendix()).contains("cached-old", "cached-next", "历史存量");
            assertThat(result.sourceUrls()).hasSize(2);
            assertThat(scope.receipt()).contains("非本次实时查询");
        } else {
            assertThat(result.systemPromptAppendix()).doesNotContain("cached-")
                    .contains("SCOPE_CACHE_EXCLUDED", "SCOPE_DEPENDENCY_EXCLUDED");
            assertThat(result.sourceUrls()).isEmpty();
            assertThat(result.citations()).isEmpty();
            assertThat(scope.receipt()).contains("隔离");
        }
    }

    private AgentWorkflowRunStore.WorkflowNode node(String id, String status, boolean valid) {
        return new AgentWorkflowRunStore.WorkflowNode(UUID.randomUUID(), id, RELEASE, 1, "READ_ONLY", true, "ALWAYS",
                "[]", "{}", "[]", "{}", "{}", valid ? "{}" : "unreadable", "cached-" + id,
                "[\"https://example.invalid/" + id + "\"]", valid ? "[]" : "unreadable", status, 1,
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 0, 0, BigDecimal.ZERO, null, null, null,
                Instant.now(), Instant.now(), List.of());
    }
}
