package com.jundaodsj.insightops.server.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.agent.application.AgentOrchestrationStore;
import com.jundaodsj.insightops.conversation.application.ChatCitation;
import com.jundaodsj.insightops.conversation.application.DurableChatRunStore;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.infrastructure.config.DeepSeekModelProperties;
import com.jundaodsj.insightops.memory.application.UserMemoryStore;
import com.jundaodsj.insightops.model.application.ChatModelRequest;
import com.jundaodsj.insightops.model.application.ChatStreamEvent;
import com.jundaodsj.insightops.model.application.ChatStreamEventType;
import com.jundaodsj.insightops.model.application.ChatStreamListener;
import com.jundaodsj.insightops.model.application.ChatStreamSession;
import com.jundaodsj.insightops.model.application.ModelCallException;
import com.jundaodsj.insightops.model.application.ModelUsage;
import com.jundaodsj.insightops.model.application.StreamingChatModelGateway;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore;
import com.jundaodsj.insightops.server.api.ChatStreamController.ChatSseEvent;
import com.jundaodsj.insightops.server.api.ChatStreamController.OrchestrationSsePayload;
import com.jundaodsj.insightops.server.repository.RepositoryAnalysisTools;
import com.jundaodsj.insightops.server.repository.RepositorySnapshot;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition;
import com.jundaodsj.insightops.model.application.ResearchModel;
import com.jundaodsj.insightops.infrastructure.config.ResearchModelsEnabled;
import org.springframework.context.annotation.Conditional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Conditional(ResearchModelsEnabled.class)
public class DurableChatRunExecutionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DurableChatRunExecutionService.class);
    private final DurableChatRunStore store;
    private final AgentLoopService agentLoop;
    private final StreamingChatModelGateway streamingGateway;
    private final DeepSeekModelProperties modelProperties;
    private final P0ChatGuardrail guardrail;
    private final UserMemoryStore userMemoryStore;
    private final DurableChatRunTerminalService terminalService;
    private final DurableChatRunProperties properties;
    private final ScheduledExecutorService heartbeatExecutor;
    private final ExecutorService attemptExecutor;
    private final DurableChatRunMetrics metrics;
    private final ObjectMapper json;
    private final RepositoryAnalysisStore repositories;
    private final RepositoryImportStore repositoryImports;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.jundaodsj.insightops.server.workflow.AgentWorkflowFixedGraphService workflowGraphs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentCheckpointService checkpoints;

    public DurableChatRunExecutionService(
            DurableChatRunStore store,
            AgentLoopService agentLoop,
            StreamingChatModelGateway streamingGateway,
            DeepSeekModelProperties modelProperties,
            P0ChatGuardrail guardrail,
            UserMemoryStore userMemoryStore,
            DurableChatRunTerminalService terminalService,
            DurableChatRunProperties properties,
            @Qualifier("durableChatHeartbeatExecutor") ScheduledExecutorService heartbeatExecutor,
            @Qualifier("durableChatAttemptExecutor") ExecutorService attemptExecutor,
            DurableChatRunMetrics metrics,
            ObjectMapper json,
            RepositoryAnalysisStore repositories,
            RepositoryImportStore repositoryImports) {
        this.store = store;
        this.agentLoop = agentLoop;
        this.streamingGateway = streamingGateway;
        this.modelProperties = modelProperties;
        this.guardrail = guardrail;
        this.userMemoryStore = userMemoryStore;
        this.terminalService = terminalService;
        this.properties = properties;
        this.heartbeatExecutor = heartbeatExecutor;
        this.attemptExecutor = attemptExecutor;
        this.metrics = metrics;
        this.json = json;
        this.repositories = repositories;
        this.repositoryImports = repositoryImports;
    }

    public void execute(DurableChatRunStore.WorkLease lease) {
        StringBuffer answer = new StringBuffer();
        try (LeaseGuard guard = new LeaseGuard(lease)) {
            guard.renewNow();
            Future<?> attempt = attemptExecutor.submit(
                    () -> executeAttempt(lease, guard, answer));
            try {
                attempt.get(properties.runTimeout().toMillis(), TimeUnit.MILLISECONDS);
            }
            catch (TimeoutException exception) {
                attempt.cancel(true);
                throw new AgentRunTimedOutException();
            }
            catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                attempt.cancel(true);
                throw new AgentRunLeaseLostException();
            }
            catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IllegalStateException(cause);
            }
        }
        catch (AgentRunTimedOutException exception) {
            fail(lease, answer, "TIMED_OUT", null);
        }
        catch (AgentLoopService.AgentLoopPausedException exception) {
            ChatSseEvent event = planPaused(lease, exception.checkpointId());
            if (!terminalService.pause(
                    lease, answer.toString(), json(event), Instant.now())) metrics.leaseLost();
        }
        catch (AgentRunCancelledException exception) {
            cancel(lease, answer);
        }
        catch (AgentRunLeaseLostException exception) {
            metrics.leaseLost();
        }
        catch (ModelCallException exception) {
            fail(lease, answer, exception.code().name(), null);
        }
        catch (AgentLoopService.AgentLoopException exception) {
            if ("CANCELLED".equals(exception.errorCode())) cancel(lease, answer);
            else fail(lease, answer, exception.errorCode(), null);
        }
        catch (com.jundaodsj.insightops.server.workflow.AgentWorkflowFixedGraphService.WorkflowExecutionException exception) {
            if ("CANCELLED".equals(exception.getMessage())) cancel(lease, answer);
            else fail(lease, answer, failureCode(exception), null);
        }
        catch (RuntimeException exception) {
            LOGGER.error("Durable chat run {} failed", lease.runId(), exception);
            fail(lease, answer, failureCode(exception), null);
        }
    }

    private void executeAttempt(
            DurableChatRunStore.WorkLease lease, LeaseGuard guard, StringBuffer answer) {
            if (lease.attemptCount() > lease.maxAttempts()) {
                fail(lease, answer, "AGENT_RUN_ATTEMPTS_EXHAUSTED", guard);
                return;
            }
            DurableChatRunStore.AttemptPreparation preparation = store.prepareAttempt(
                    lease.runId(), lease.leaseToken(), Instant.now());
            if (preparation.recovered()) {
                metrics.recovered();
                append(lease, runRecovered(lease, preparation.recoveryCheckpointId()));
            }
            UUID recoveryCheckpointId = preparation.recoveryCheckpointId();
            AgentToolDefinition.AccessLevel accessLevel =
                    AgentToolDefinition.AccessLevel.valueOf(lease.accessLevel());
            ActorContext actor = new ActorContext(lease.ownerUserId(), lease.workspaceId());
            var sources = store.boundary(actor, lease.runId(), null)
                    .map(pin -> ResearchScope.resolve(lease.userPrompt(), pin.requested(), pin.effective()))
                    .orElseGet(() -> ResearchScope.from(lease.userPrompt()));
            String prompt = sources.providedOnly() ? lease.userPrompt() : lease.contextualPrompt();
            AgentLoopService.LoopResult loopResult;
            var workflow = workflowGraphs == null ? null : workflowGraphs.findWorkflow(lease.runId()).orElse(null);
            RepositorySnapshot repository = null;
            if (workflow != null) {
                loopResult = workflowGraphs.execute(workflow,
                        new com.jundaodsj.insightops.server.workflow.AgentWorkflowFixedGraphService.Request(
                                lease.runId(), lease.workspaceId(), lease.ownerUserId(),
                                lease.systemAdmin(), accessLevel, lease.leaseToken(),
                                lease.attemptCount(), lease.workerId(), recoveryCheckpointId, sources),
                        progress(lease), guard::isActive);
            }
            else {
                repository = sources.providedOnly() ? null : openRepository(actor, lease);
                loopResult = agentLoop.run(new AgentLoopService.LoopRequest(
                                lease.runId(), lease.workspaceId(), lease.ownerUserId(),
                                lease.systemAdmin(), accessLevel, prompt,
                                lease.resumeCheckpointId(), null, false, recoveryCheckpointId, preparation.researchModel(),
                                repository, sources),
                        progress(lease), guard::isActive);
            }
            guard.renewNow();
            guardrail.verifyCitationSources(loopResult.citations());

            var linkedInputs = workflow == null || sources.providedOnly() ? Map.<String, Object>of() : workflowGraphs.linkedSystemInputs(workflow);
            String systemPrompt = repository == null
                    ? guardrail.researchSystemPrompt(linkedInputs, () -> sources.providedOnly() ? "" : userMemoryStore.prompt(actor, 20),
                            loopResult.systemPromptAppendix())
                    : RepositoryAnalysisTools.ANSWER_PROMPT + guardrail.systemPolicy()
                            + "\n<repository_outline>\n" + json(RepositoryAnalysisTools.initialOutline(repository))
                            + "\n</repository_outline>\n" + loopResult.systemPromptAppendix();
            var scope = UpgradeEvidenceScope.parse(repository == null && workflow == null ? lease.userPrompt() : null);
            systemPrompt += sources.guidance() + scope.guidance() + sources.receipt();
            if (repository != null) {
                String stop = repositoryStop(loopResult);
                if (stop != null) {
                    failRepository(lease, guard, answer, loopResult, preparation.researchModel(), stop);
                    return;
                }
                if (loopResult.limitReached()) {
                    systemPrompt += "\n本次仅完成部分取证。先列已核实的重点及行号，再列缺口。控制在 1200 字内。";
                }
            }
            Completion completion;
            try {
                completion = streamAnswer(lease, guard, answer, systemPrompt, prompt,
                        loopResult.planningUsage(), preparation.researchModel());
            } catch (ModelCallException error) {
                if (repository == null) throw error;
                failRepository(lease, guard, answer, loopResult, preparation.researchModel(), error.code().name());
                return;
            }
            String body = answer.toString();
            String review = scope.review(body) + scope.followUp(body) + sources.receipt();
            if (!review.isEmpty()) {
                answer.append(review);
                append(lease, delta(lease, review));
            }
            ChatSseEvent completed = completed(lease, completion.event(),
                    loopResult.sourceUrls(), loopResult.citations());
            if (!terminalService.succeed(
                    lease, answer.toString(), completion.event().provider(),
                    completion.event().model(), completion.event().usage(),
                    loopResult.citations(), json(completed), Instant.now())) {
                throw new AgentRunLeaseLostException();
            }
            settleCostSafely(lease.runId(), completion.event());
    }

    static String repositoryStop(AgentLoopService.LoopResult result) {
        var budget = result.budget();
        if (budget != null && ("MAX_MODEL_TOKENS".equals(budget.exhaustionReason())
                || "MAX_ESTIMATED_COST".equals(budget.exhaustionReason()))) return budget.exhaustionReason();
        return result.citations().isEmpty() ? "REPOSITORY_NO_SOURCE_EVIDENCE" : null;
    }

    static String repositoryProgress(AgentLoopService.LoopResult result, String reason) {
        String notice = switch (reason) {
            case "MAX_MODEL_TOKENS", "MAX_ESTIMATED_COST" -> "已达到本次分析预算，停止模型请求。";
            case "REPOSITORY_NO_SOURCE_EVIDENCE" -> "未取得可引用的源码行。请检查导入版本和文件清单。";
            case "TIMED_OUT" -> "任务超时。以下进度截至最后一个已保存的检查点。";
            case "PLANNING_INTERRUPTED" -> "分析中断。以下进度截至最后一个已保存的检查点。";
            default -> "生成回答时模型请求中断，以下记录可用于继续核对。";
        };
        var text = new StringBuilder("\n\n### 部分进度 · 未形成完整报告\n\n").append(notice);
        if (!result.citations().isEmpty()) {
            text.append("\n\n已读取的文件和行号（未运行项目测试）\n");
            for (var item : result.citations()) {
                // Display paths as plain text, never render markup from an uploaded filename.
                text.append("\n- ").append(item.label()).append(" · ")
                        .append(item.title().replaceAll("[^\\p{L}\\p{N}./_–: -]", "·"));
            }
        }
        if (result.budget() != null) {
            text.append("\n\n已记录的规划用量为 ").append(result.budget().usedModelTokens())
                    .append(" Token，估算 ¥").append(result.budget().estimatedCostCny())
                    .append("，未包含未返回用量的请求。");
        }
        return text.toString();
    }

    private void failRepository(DurableChatRunStore.WorkLease lease, LeaseGuard guard, StringBuffer answer,
                                AgentLoopService.LoopResult result, ResearchModel model, String code) {
        guard.renewNow();
        answer.append(repositoryProgress(result, code));
        if (!terminalService.fail(lease, answer.toString(), code, json(simple("error", lease, null, code)), Instant.now())) {
            metrics.leaseLost();
            return;
        }
        try {
            agentLoop.settleCost(lease.runId(), result.planningUsage(), model == null ? "deepseek" : model.provider(),
                    model == null ? modelProperties.model() : model.modelId());
        } catch (RuntimeException exception) {
            LOGGER.error("Failed to settle repository planning cost for run {}", lease.runId(), exception);
        }
    }

    // Both the attempt timer and a different queue worker can win the timeout race.
    // Read the last committed checkpoint, never consume it or echo raw observations.
    private String savedProgress(DurableChatRunStore.WorkLease lease, String reason) {
        if (checkpoints == null) return "";
        try {
            var actor = new ActorContext(lease.ownerUserId(), lease.workspaceId());
            var boundary = store.boundary(actor, lease.runId(), null);
            if (boundary.isEmpty() || ResearchScope.resolve(lease.userPrompt(),
                    boundary.get().requested(), boundary.get().effective()).providedOnly()) return "";
            var state = checkpoints.restoreForTakeover(null, lease.runId(), lease.workspaceId(), lease.ownerUserId());
            String prefix = "/api/v1/runs/" + lease.runId() + "/repository-evidence/";
            var sources = state.resumeState().citations().stream()
                    .filter(c -> "REPOSITORY_SOURCE".equals(c.sourceType()) && c.url() != null && c.url().startsWith(prefix))
                    .toList();
            if (sources.isEmpty()) return "";
            guardrail.verifyCitationSources(sources);
            return repositoryProgress(new AgentLoopService.LoopResult("", List.of(), sources,
                    ModelUsage.unknown(), 0, true, null, state.budget()), reason);
        } catch (AgentCheckpointService.CheckpointException unavailable) {
            return "";
        } catch (RuntimeException unavailable) {
            LOGGER.warn("Cannot read progress for run {}", lease.runId(), unavailable);
            return "";
        }
    }

    void timeout(DurableChatRunStore.WorkLease lease) {
        String progress = savedProgress(lease, "TIMED_OUT");
        Instant now = Instant.now();
        if (terminalService.fail(
                lease, progress, "TIMED_OUT",
                json(simple("error", lease, null, "TIMED_OUT")), now)) {
            releaseCostSafely(lease.runId(), "TIMED_OUT");
            LOGGER.warn("Durable chat run {} exceeded total timeout and was fenced",
                    lease.runId());
        }
        else metrics.leaseLost();
    }

    private RepositorySnapshot openRepository(ActorContext actor, DurableChatRunStore.WorkLease lease) {
        var imported = repositoryImports.findForRun(actor, lease.runId(), lease.resumeCheckpointId());
        if (imported.isPresent()) return RepositorySnapshot.open(repositoryImports, imported.get());
        var legacy = repositories.findSource(actor, lease.runId());
        if (legacy.isEmpty() && lease.resumeCheckpointId() != null) {
            legacy = repositories.findSourceFromCheckpoint(actor, lease.resumeCheckpointId());
        }
        if (legacy.isPresent()) return RepositorySnapshot.read(json, legacy.get());
        if (lease.sessionId() == null) return null;
        var sessionImport = repositoryImports.findInSession(actor, lease.sessionId());
        if (sessionImport.isPresent()) return RepositorySnapshot.open(repositoryImports, sessionImport.get());
        return repositories.findInSession(actor, lease.sessionId())
                .map(files -> RepositorySnapshot.read(json, files)).orElse(null);
    }

    private Completion streamAnswer(
            DurableChatRunStore.WorkLease lease,
            LeaseGuard guard,
            StringBuffer answer,
            String systemPrompt,
            String userPrompt,
            ModelUsage planningUsage, ResearchModel model) {
        CompletableFuture<ChatStreamEvent> terminal = new CompletableFuture<>();
        int outputTokens = model == null ? modelProperties.maxOutputTokens() : agentLoop.answerOutputTokens(model);
        ChatStreamSession session = streamingGateway.stream(
                new ChatModelRequest(systemPrompt, userPrompt,
                        modelProperties.temperature(), outputTokens, model),
                new ChatStreamListener() {
                    @Override
                    public void onEvent(ChatStreamEvent event) {
                        try {
                            if (event.type() == ChatStreamEventType.CONTENT_DELTA) {
                                answer.append(event.content());
                                append(lease, delta(lease, event.content()));
                                return;
                            }
                            ModelUsage total = planningUsage.plus(event.usage());
                            terminal.complete(ChatStreamEvent.completed(
                                    event.provider(), event.model(), total,
                                    event.duration(), event.timeToFirstToken()));
                        }
                        catch (RuntimeException exception) {
                            terminal.completeExceptionally(exception);
                        }
                    }

                    @Override
                    public void onError(ModelCallException exception) {
                        terminal.completeExceptionally(exception);
                    }
                });
        while (true) {
            try {
                return new Completion(terminal.get(250, TimeUnit.MILLISECONDS));
            }
            catch (TimeoutException ignored) {
                if (!guard.isActive()) {
                    session.cancel();
                    guard.throwControlFailure();
                }
            }
            catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                session.cancel();
                throw new AgentRunLeaseLostException();
            }
            catch (ExecutionException exception) {
                session.cancel();
                Throwable cause = exception.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException(cause);
            }
        }
    }

    private AgentToolDispatcher.ProgressListener progress(DurableChatRunStore.WorkLease lease) {
        return new AgentToolDispatcher.ProgressListener() {
            @Override
            public void onStarted(UUID toolCallId, String toolName, int round) {
                append(lease, toolEvent("tool_started", lease, toolCallId, toolName, null, null));
            }

            @Override
            public void onCompleted(
                    UUID toolCallId, String toolName, int round, int resultCount, String model) {
                append(lease, toolCompleted(lease, toolCallId, toolName, resultCount, model));
            }

            @Override
            public void onFailed(
                    UUID toolCallId, String toolName, int round, String errorCode) {
                append(lease, toolEvent("tool_failed", lease, toolCallId, toolName, errorCode, null));
            }

            @Override
            public void onApprovalRequired(
                    UUID toolCallId, String toolName, int round,
                    UUID approvalId, Instant expiresAt, String summary) {
                append(lease, toolEvent(
                        "tool_approval_required", lease, toolCallId, toolName, null,
                        summary + "\n审批编号：" + approvalId + "\n到期时间：" + expiresAt));
            }

            @Override
            public void onRetrying(
                    UUID toolCallId, String toolName, int round, int nextAttempt,
                    long delayMs, String errorCode) {
                append(lease, toolEvent(
                        "tool_retrying", lease, toolCallId, toolName, errorCode,
                        "第 " + nextAttempt + " 次尝试将在 " + delayMs + " ms 后开始"));
            }

            @Override
            public void onPlanCreated(UUID planId, int version, int maxNodes, int maxParallelism) {
                append(lease, event(
                        "plan_created", lease, null, null, null, null, null, null,
                        new OrchestrationSsePayload(
                                planId.toString(), null, "ACTIVE", version, null,
                                maxNodes, maxParallelism, null, null, null, null,
                                List.of(), null, null)));
            }

            @Override
            public void onPlanNodeState(
                    UUID nodeId, String toolName, int round, String status,
                    List<UUID> dependencyIds, String errorCode) {
                append(lease, event(
                        "plan_node_state", lease, null, errorCode, toolName, null,
                        null, null, new OrchestrationSsePayload(
                                null, nodeId.toString(), status, null, round,
                                null, null, null, null, null, null,
                                dependencyIds.stream().map(UUID::toString).toList(),
                                errorCode, null)));
            }

            @Override
            public void onBudgetUpdated(AgentOrchestrationStore.BudgetSnapshot budget) {
                append(lease, budgetEvent("budget_updated", lease, budget));
            }

            @Override
            public void onBudgetExhausted(AgentOrchestrationStore.BudgetSnapshot budget) {
                append(lease, budgetEvent("budget_exhausted", lease, budget));
            }
        };
    }

    private void append(DurableChatRunStore.WorkLease lease, ChatSseEvent event) {
        if (store.appendEvent(
                lease.runId(), lease.leaseToken(), event.type(), json(event), Instant.now()).isEmpty()) {
            DurableChatRunStore.LeaseControl control = store.renewLease(
                    lease.runId(), lease.leaseToken(), properties.leaseDuration(), Instant.now());
            if (control == DurableChatRunStore.LeaseControl.CANCEL_REQUESTED) {
                throw new AgentRunCancelledException();
            }
            throw new AgentRunLeaseLostException();
        }
    }

    private void cancel(DurableChatRunStore.WorkLease lease, StringBuffer answer) {
        if (terminalService.cancel(
                lease, answer.toString(), json(simple("cancelled", lease, null, null)),
                Instant.now())) {
            releaseCostSafely(lease.runId(), "CANCELLED");
            metrics.cancelled();
        }
        else metrics.leaseLost();
    }

    private void fail(
            DurableChatRunStore.WorkLease lease, StringBuffer answer,
            String failureCode, LeaseGuard guard) {
        DurableChatRunStore.LeaseControl control = guard == null
                ? store.renewLease(lease.runId(), lease.leaseToken(),
                        properties.leaseDuration(), Instant.now())
                : guard.control();
        if (control == DurableChatRunStore.LeaseControl.CANCEL_REQUESTED) {
            cancel(lease, answer);
            return;
        }
        if (control == DurableChatRunStore.LeaseControl.LOST) {
            metrics.leaseLost();
            return;
        }
        String reason = "TIMED_OUT".equals(failureCode) ? "TIMED_OUT" : "PLANNING_INTERRUPTED";
        String progress = savedProgress(lease, reason);
        if (terminalService.fail(
                lease, answer.toString() + progress, failureCode,
                json(simple("error", lease, null, failureCode)), Instant.now())) {
            releaseCostSafely(lease.runId(), failureCode);
        }
        else metrics.leaseLost();
    }

    private void releaseCostSafely(UUID runId, String reason) {
        try { agentLoop.releaseCost(runId, reason); }
        catch (RuntimeException exception) {
            LOGGER.error("Failed to release durable Agent cost for run {}", runId, exception);
        }
    }

    private void settleCostSafely(UUID runId, ChatStreamEvent event) {
        try { agentLoop.settleCost(runId, event.usage(), event.provider(), event.model()); }
        catch (RuntimeException exception) {
            LOGGER.error("Failed to settle durable Agent cost for run {}", runId, exception);
        }
    }

    private ChatSseEvent runRecovered(
            DurableChatRunStore.WorkLease lease, UUID checkpointId) {
        return event("run_recovered", lease,
                checkpointId == null ? "从头安全重放" : "从安全点 " + checkpointId + " 恢复",
                null, null, null, null, null,
                new OrchestrationSsePayload(
                        null, null, "RECOVERING", null, null, null, null,
                        null, null, null, null, List.of(), null, null));
    }

    private ChatSseEvent delta(DurableChatRunStore.WorkLease lease, String content) {
        return event("delta", lease, content, null, null, null, null, null, null);
    }

    private ChatSseEvent completed(
            DurableChatRunStore.WorkLease lease, ChatStreamEvent value,
            List<String> sources, List<ChatCitation> citations) {
        return event("completed", lease, null, null, null, null, sources, citations, null,
                value.provider(), value.model(), value.usage(), value.duration().toMillis(),
                value.timeToFirstToken() == null ? null : value.timeToFirstToken().toMillis(),
                null, null, null);
    }

    private ChatSseEvent planPaused(DurableChatRunStore.WorkLease lease, UUID checkpointId) {
        return event("plan_paused", lease, checkpointId.toString(), null, null, null,
                null, null, new OrchestrationSsePayload(
                        null, null, "PAUSED", null, null, null, null,
                        null, null, null, null, List.of(), null, null));
    }

    private ChatSseEvent toolCompleted(
            DurableChatRunStore.WorkLease lease, UUID callId, String name,
            int resultCount, String model) {
        boolean retrieval = KnowledgeRagService.TOOL_NAME.equals(name);
        return event("tool_completed", lease, null, null, name, callId,
                null, null, null, null, null, null, null, null,
                retrieval ? null : resultCount, retrieval ? resultCount : null,
                retrieval ? model : null);
    }

    private ChatSseEvent toolEvent(
            String type, DurableChatRunStore.WorkLease lease, UUID callId,
            String name, String errorCode, String content) {
        return event(type, lease, content, errorCode, name, callId, null, null, null);
    }

    private ChatSseEvent budgetEvent(
            String type, DurableChatRunStore.WorkLease lease,
            AgentOrchestrationStore.BudgetSnapshot budget) {
        return event(type, lease, null, null, null, null, null, null,
                new OrchestrationSsePayload(
                        null, null, budget.status(), null, null, null, null,
                        budget.usedNodes(), budget.usedToolAttempts(), budget.usedModelTokens(),
                        budget.estimatedCostCny(), List.of(), null, budget.exhaustionReason()));
    }

    private ChatSseEvent simple(
            String type, DurableChatRunStore.WorkLease lease,
            String content, String errorCode) {
        return event(type, lease, content, errorCode, null, null, null, null, null);
    }

    private ChatSseEvent event(
            String type, DurableChatRunStore.WorkLease lease, String content, String errorCode,
            String toolName, UUID toolCallId, List<String> sources,
            List<ChatCitation> citations, OrchestrationSsePayload orchestration) {
        return event(type, lease, content, errorCode, toolName, toolCallId,
                sources, citations, orchestration, null, null, null,
                null, null, null, null, null);
    }

    private ChatSseEvent event(
            String type, DurableChatRunStore.WorkLease lease, String content, String errorCode,
            String toolName, UUID toolCallId, List<String> sources,
            List<ChatCitation> citations, OrchestrationSsePayload orchestration,
            String provider, String model, ModelUsage usage, Long durationMs,
            Long firstTokenMs, Integer releaseCount, Integer retrievalCount,
            String retrievalModel) {
        return new ChatSseEvent(
                type, lease.runId().toString(), lease.sessionId(), 0, Instant.now(), lease.traceId(),
                content, provider, model, usage, durationMs, firstTokenMs, errorCode,
                toolName, toolCallId, releaseCount, retrievalCount, retrievalModel,
                sources == null ? List.of() : List.copyOf(sources),
                citations == null ? List.of() : List.copyOf(citations), orchestration);
    }

    private String json(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException exception) {
            throw new IllegalStateException("CHAT_EVENT_SERIALIZATION_FAILED", exception);
        }
    }

    private static String failureCode(RuntimeException exception) {
        if (exception instanceof com.jundaodsj.insightops.server.workflow.AgentWorkflowFixedGraphService.WorkflowExecutionException
                && exception.getMessage() != null && !exception.getMessage().isBlank()) {
            String workflowCode = exception.getMessage().strip();
            return workflowCode.length() <= 64 ? workflowCode : workflowCode.substring(0, 64);
        }
        String code = exception.getClass().getSimpleName()
                .replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase(java.util.Locale.ROOT);
        return code.length() <= 64 ? code : code.substring(0, 64);
    }

    private final class LeaseGuard implements AutoCloseable {
        private final DurableChatRunStore.WorkLease lease;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile DurableChatRunStore.LeaseControl control =
                DurableChatRunStore.LeaseControl.ACTIVE;
        private volatile Instant validUntil;
        private final ScheduledFuture<?> heartbeat;

        private LeaseGuard(DurableChatRunStore.WorkLease lease) {
            this.lease = lease;
            validUntil = lease.leaseExpiresAt();
            long intervalMs = Math.max(1_000, properties.heartbeatInterval().toMillis());
            heartbeat = heartbeatExecutor.scheduleWithFixedDelay(
                    this::heartbeat, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }

        private void heartbeat() {
            if (closed.get() || control != DurableChatRunStore.LeaseControl.ACTIVE) return;
            Instant now = Instant.now();
            try {
                control = store.renewLease(
                        lease.runId(), lease.leaseToken(), properties.leaseDuration(), now);
                if (control == DurableChatRunStore.LeaseControl.ACTIVE) {
                    validUntil = now.plus(properties.leaseDuration());
                }
            }
            catch (RuntimeException exception) {
                if (!now.isBefore(validUntil)) control = DurableChatRunStore.LeaseControl.LOST;
            }
        }

        private void renewNow() {
            control = store.renewLease(
                    lease.runId(), lease.leaseToken(), properties.leaseDuration(), Instant.now());
            if (control == DurableChatRunStore.LeaseControl.ACTIVE) {
                validUntil = Instant.now().plus(properties.leaseDuration());
                return;
            }
            throwControlFailure();
        }

        private boolean isActive() {
            if (control != DurableChatRunStore.LeaseControl.ACTIVE) return false;
            if (!Instant.now().isBefore(validUntil)) {
                control = DurableChatRunStore.LeaseControl.LOST;
                return false;
            }
            return true;
        }

        private DurableChatRunStore.LeaseControl control() { return control; }

        private void throwControlFailure() {
            if (control == DurableChatRunStore.LeaseControl.CANCEL_REQUESTED) {
                throw new AgentRunCancelledException();
            }
            throw new AgentRunLeaseLostException();
        }

        @Override
        public void close() {
            closed.set(true);
            heartbeat.cancel(false);
        }
    }

    private record Completion(ChatStreamEvent event) {
    }

    private static final class AgentRunLeaseLostException extends RuntimeException {
    }

    private static final class AgentRunCancelledException extends RuntimeException {
    }

    private static final class AgentRunTimedOutException extends RuntimeException {
    }
}
