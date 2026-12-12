package com.jundaodsj.insightops.server.api;

import com.jundaodsj.insightops.infrastructure.config.DeepSeekModelProperties;
import com.jundaodsj.insightops.conversation.application.ChatRunStore;
import com.jundaodsj.insightops.conversation.application.ChatCitation;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.memory.application.UserMemoryStore;
import com.jundaodsj.insightops.model.application.ChatModelRequest;
import com.jundaodsj.insightops.model.application.ChatStreamEvent;
import com.jundaodsj.insightops.model.application.ChatStreamEventType;
import com.jundaodsj.insightops.model.application.ChatStreamListener;
import com.jundaodsj.insightops.model.application.ModelCallException;
import com.jundaodsj.insightops.model.application.ModelUsage;
import com.jundaodsj.insightops.model.application.StreamingChatModelGateway;
import com.jundaodsj.insightops.server.chat.AgentLoopService;
import com.jundaodsj.insightops.server.chat.ChatStreamSessionRegistry;
import com.jundaodsj.insightops.server.chat.ChatQuickReplyPolicy;
import com.jundaodsj.insightops.server.chat.DurableChatRunCoordinator;
import com.jundaodsj.insightops.server.chat.DurableChatStreamService;
import com.jundaodsj.insightops.server.chat.KnowledgeRagService;
import com.jundaodsj.insightops.server.chat.P0ChatGuardrail;
import com.jundaodsj.insightops.server.chat.ProjectEventEvidenceService;
import com.jundaodsj.insightops.server.chat.ReleaseToolService;
import com.jundaodsj.insightops.server.auth.CurrentAccount;
import com.jundaodsj.insightops.tool.application.github.GitHubToolErrorCode;
import com.jundaodsj.insightops.tool.application.github.GitHubToolException;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import com.jundaodsj.insightops.model.application.ResearchModel;
import com.jundaodsj.insightops.infrastructure.config.ResearchModelCatalog;
import com.jundaodsj.insightops.infrastructure.config.ResearchModelsEnabled;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

@RestController
@RequestMapping("/api/v1/chat/streams")
@Conditional(ResearchModelsEnabled.class)
public class ChatStreamController {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChatStreamController.class);

    private final ResearchModelCatalog models;
    private final StreamingChatModelGateway streamingGateway;
    private final ChatStreamSessionRegistry sessionRegistry;
    private final DeepSeekModelProperties modelProperties;
    private final ChatRunStore chatRunStore;
    private final ReleaseToolService releaseToolService;
    private final KnowledgeRagService knowledgeRagService;
    private final ProjectEventEvidenceService projectEventEvidenceService;
    private final AgentLoopService agentLoopService;
    private final P0ChatGuardrail guardrail;
    private final UserMemoryStore userMemoryStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DurableChatRunCoordinator durableChatRuns;

    @org.springframework.beans.factory.annotation.Autowired
    public ChatStreamController(
            StreamingChatModelGateway streamingGateway,
            ChatStreamSessionRegistry sessionRegistry,
            DeepSeekModelProperties modelProperties,
            ChatRunStore chatRunStore,
            ReleaseToolService releaseToolService,
            KnowledgeRagService knowledgeRagService,
            ProjectEventEvidenceService projectEventEvidenceService,
            AgentLoopService agentLoopService,
            P0ChatGuardrail guardrail,
            UserMemoryStore userMemoryStore, ResearchModelCatalog models) {
        this.models = models;
        this.streamingGateway = streamingGateway;
        this.sessionRegistry = sessionRegistry;
        this.modelProperties = modelProperties;
        this.chatRunStore = chatRunStore;
        this.releaseToolService = releaseToolService;
        this.knowledgeRagService = knowledgeRagService;
        this.projectEventEvidenceService = projectEventEvidenceService;
        this.agentLoopService = agentLoopService;
        this.guardrail = guardrail;
        this.userMemoryStore = userMemoryStore;
    }

    public ChatStreamController(
            StreamingChatModelGateway streamingGateway,
            ChatStreamSessionRegistry sessionRegistry,
            DeepSeekModelProperties modelProperties,
            ChatRunStore chatRunStore,
            ReleaseToolService releaseToolService,
            KnowledgeRagService knowledgeRagService,
            ProjectEventEvidenceService projectEventEvidenceService,
            P0ChatGuardrail guardrail,
            UserMemoryStore userMemoryStore) {
        this(streamingGateway, sessionRegistry, modelProperties, chatRunStore,
                releaseToolService, knowledgeRagService, projectEventEvidenceService,
                null, guardrail, userMemoryStore, new ResearchModelCatalog(modelProperties, "", "", ""));
    }

    public ChatStreamController(
            StreamingChatModelGateway streamingGateway,
            ChatStreamSessionRegistry sessionRegistry,
            DeepSeekModelProperties modelProperties,
            ChatRunStore chatRunStore,
            ReleaseToolService releaseToolService,
            KnowledgeRagService knowledgeRagService,
            P0ChatGuardrail guardrail,
            UserMemoryStore userMemoryStore) {
        this(streamingGateway, sessionRegistry, modelProperties, chatRunStore,
                releaseToolService, knowledgeRagService, null, guardrail, userMemoryStore);
    }

    public ChatStreamController(
            StreamingChatModelGateway streamingGateway,
            ChatStreamSessionRegistry sessionRegistry,
            DeepSeekModelProperties modelProperties,
            ChatRunStore chatRunStore,
            ReleaseToolService releaseToolService,
            P0ChatGuardrail guardrail,
            UserMemoryStore userMemoryStore) {
        this(streamingGateway, sessionRegistry, modelProperties, chatRunStore,
                releaseToolService, null, guardrail, userMemoryStore);
    }

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @Valid @RequestBody ChatStreamRequest body,
            HttpServletRequest request) {
        UUID runUuid = UUID.randomUUID();
        String runId = runUuid.toString();
        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        var account = CurrentAccount.account(request);
        ActorContext actor = account.actor();
        Instant startedAt = Instant.now();
        String userMessage;
        try {
            userMessage = guardrail.normalizeInput(body.message());
        }
        catch (P0ChatGuardrail.GuardrailViolation exception) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Chat input rejected by safety policy");
        }
        String inherited = body.resumeCheckpointId() == null ? null : durableChatRuns == null
                ? "PROVIDED" : durableChatRuns.inheritedBoundary(actor, null, body.resumeCheckpointId());
        var sources = com.jundaodsj.insightops.server.chat.ResearchScope.resolve(userMessage, body.sourceScope(), inherited);
        List<ChatRunStore.StoredMessage> history = sources.providedOnly() || body.sessionId() == null
                ? List.of()
                : chatRunStore.recentMessages(actor, body.sessionId(), 20);
        ResearchModel selected;
        try {
            selected = models.resolve(body.modelChoice());
        } catch (IllegalArgumentException exception) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage());
        }
        UUID sessionId = chatRunStore.startRun(actor, runUuid, body.sessionId(), traceId, userMessage, startedAt, selected);
        if (durableChatRuns != null) durableChatRuns.pin(actor, runUuid, sources);
        Optional<String> quickReply = ChatQuickReplyPolicy.answer(
                userMessage, selected == null ? modelProperties.model() : selected.label());
        if (quickReply.isPresent()) {
            return quickReply(runUuid, sessionId, traceId, quickReply.orElseThrow(), startedAt);
        }
        if (durableChatRuns != null && durableChatRuns.enabled() && agentLoopService != null) {
            try {
                return durableChatRuns.enqueueAndOpen(
                        actor, runUuid, sessionId, traceId,
                        "SYSTEM_ADMIN".equals(account.systemRole()),
                        toolAccess(account.systemRole(), account.role()),
                        userMessage, sources.providedOnly() ? userMessage : guardrail.contextualUserPrompt(history, userMessage),
                        body.resumeCheckpointId(), startedAt);
            }
            catch (RuntimeException exception) {
                LOGGER.error("Failed to enqueue durable chat run {}", runId, exception);
                chatRunStore.failRun(runUuid, "", "CHAT_QUEUE_ERROR", Instant.now());
                throw new org.springframework.web.server.ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Chat queue is temporarily unavailable", exception);
            }
        }
        AtomicLong sequence = new AtomicLong();
        StringBuffer answer = new StringBuffer();
        SseEmitter emitter = new SseEmitter(modelProperties.requestTimeoutSeconds() * 1_000L);

        sessionRegistry.register(runId, () -> {
            try {
                if (agentLoopService != null) agentLoopService.releaseCost(runUuid, "CANCELLED");
                chatRunStore.cancelRun(runUuid, answer.toString(), Instant.now());
            }
            catch (RuntimeException exception) {
                LOGGER.error("Failed to persist cancellation for run {}", runId, exception);
            }
            finally {
                send(emitter, ChatSseEvent.cancelled(
                        runId, sessionId, sequence.incrementAndGet(), traceId));
                emitter.complete();
            }
        });
        emitter.onCompletion(() -> cancelDisconnectedRun(runUuid, runId, answer));
        emitter.onError(error -> cancelDisconnectedRun(runUuid, runId, answer));
        emitter.onTimeout(() -> {
            if (sessionRegistry.disconnect(runId)) {
                failRunSafely(runUuid, answer, "TIMED_OUT");
                send(emitter, ChatSseEvent.error(
                        runId,
                        sessionId,
                        sequence.incrementAndGet(),
                        traceId,
                        "TIMED_OUT"));
            }
            emitter.complete();
        });

        if (!send(emitter, ChatSseEvent.started(
                runId, sessionId, sequence.incrementAndGet(), traceId))) {
            cancelDisconnectedRun(runUuid, runId, answer);
            return emitter;
        }

        String researchPrompt = sources.providedOnly() ? userMessage : guardrail.contextualUserPrompt(history, userMessage);
        Optional<ReleaseToolService.ToolEvidence> toolEvidence = Optional.empty();
        Optional<KnowledgeRagService.RagEvidence> ragEvidence = Optional.empty();
        Optional<ProjectEventEvidenceService.EventEvidence> eventEvidence = Optional.empty();
        AgentLoopService.LoopResult loopResult = null;
        if (agentLoopService != null) {
            try {
                loopResult = agentLoopService.run(
                        new AgentLoopService.LoopRequest(
                                runUuid, actor.workspaceId(), actor.userId(),
                                "SYSTEM_ADMIN".equals(account.systemRole()),
                                toolAccess(account.systemRole(), account.role()),
                                researchPrompt, body.resumeCheckpointId(), null, false, null, selected, null, sources),
                        new com.jundaodsj.insightops.server.chat.AgentToolDispatcher.ProgressListener() {
                            @Override
                            public void onStarted(UUID toolCallId, String toolName, int round) {
                                if (!send(emitter, ChatSseEvent.toolStarted(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onCompleted(UUID toolCallId, String toolName, int round,
                                                    int resultCount, String model) {
                                boolean sent = KnowledgeRagService.TOOL_NAME.equals(toolName)
                                        ? send(emitter, ChatSseEvent.retrievalCompleted(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName, resultCount, model))
                                        : send(emitter, ChatSseEvent.toolCompleted(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName, resultCount));
                                if (!sent) cancelDisconnectedRun(runUuid, runId, answer);
                            }

                            @Override
                            public void onFailed(UUID toolCallId, String toolName, int round,
                                                 String errorCode) {
                                if (!send(emitter, ChatSseEvent.toolFailed(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName, errorCode))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onApprovalRequired(
                                    UUID toolCallId, String toolName, int round,
                                    UUID approvalId, Instant expiresAt, String summary) {
                                if (!send(emitter, ChatSseEvent.approvalRequired(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName, approvalId, expiresAt, summary))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onRetrying(
                                    UUID toolCallId,
                                    String toolName,
                                    int round,
                                    int nextAttempt,
                                    long delayMs,
                                    String errorCode) {
                                if (!send(emitter, ChatSseEvent.toolRetrying(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName, nextAttempt, delayMs, errorCode))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onPlanCreated(
                                    UUID planId, int version, int maxNodes, int maxParallelism) {
                                if (!send(emitter, ChatSseEvent.planCreated(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        planId, version, maxNodes, maxParallelism))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onPlanNodeState(
                                    UUID nodeId, String toolName, int round, String status,
                                    List<UUID> dependencyIds, String errorCode) {
                                if (!send(emitter, ChatSseEvent.planNodeState(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        nodeId, toolName, round, status, dependencyIds, errorCode))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onBudgetUpdated(
                                    com.jundaodsj.insightops.agent.application.AgentOrchestrationStore.BudgetSnapshot budget) {
                                if (!send(emitter, ChatSseEvent.budget(
                                        "budget_updated", runId, sessionId,
                                        sequence.incrementAndGet(), traceId, budget))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onBudgetExhausted(
                                    com.jundaodsj.insightops.agent.application.AgentOrchestrationStore.BudgetSnapshot budget) {
                                if (!send(emitter, ChatSseEvent.budget(
                                        "budget_exhausted", runId, sessionId,
                                        sequence.incrementAndGet(), traceId, budget))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }
                        },
                        () -> sessionRegistry.isActive(runId));
            }
            catch (ModelCallException exception) {
                failRunSafely(runUuid, answer, exception.code().name());
                send(emitter, ChatSseEvent.error(
                        runId, sessionId, sequence.incrementAndGet(), traceId,
                        exception.code().name()));
                sessionRegistry.complete(runId);
                emitter.complete();
                return emitter;
            }
            catch (AgentLoopService.AgentLoopPausedException exception) {
                chatRunStore.pauseRun(runUuid, answer.toString(), Instant.now());
                send(emitter, ChatSseEvent.planPaused(
                        runId, sessionId, sequence.incrementAndGet(), traceId,
                        exception.checkpointId()));
                sessionRegistry.complete(runId);
                emitter.complete();
                return emitter;
            }
            catch (AgentLoopService.AgentLoopException exception) {
                if (!sessionRegistry.isActive(runId)) return emitter;
                failRunSafely(runUuid, answer, exception.errorCode());
                send(emitter, ChatSseEvent.error(
                        runId, sessionId, sequence.incrementAndGet(), traceId,
                        exception.errorCode()));
                sessionRegistry.complete(runId);
                emitter.complete();
                return emitter;
            }
        }
        else if (!sources.restricted()) {
            try {
                toolEvidence = releaseToolService.execute(
                        actor.workspaceId(), runUuid, userMessage, previousUserQuestions(history),
                        new ReleaseToolService.ToolProgressListener() {
                            @Override
                            public void onStarted(UUID toolCallId, String toolName) {
                                if (!send(emitter, ChatSseEvent.toolStarted(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }

                            @Override
                            public void onCompleted(UUID toolCallId, String toolName,
                                                    int releaseCount) {
                                if (!send(emitter, ChatSseEvent.toolCompleted(
                                        runId, sessionId, sequence.incrementAndGet(), traceId,
                                        toolCallId, toolName, releaseCount))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                            }
                        });
            }
            catch (GitHubToolException exception) {
                String errorCode = toolErrorCode(exception.code());
                failRunSafely(runUuid, answer, errorCode);
                send(emitter, ChatSseEvent.error(
                        runId, sessionId, sequence.incrementAndGet(), traceId, errorCode));
                sessionRegistry.complete(runId);
                emitter.complete();
                return emitter;
            }
            if (!sessionRegistry.isActive(runId)) return emitter;

            ragEvidence = knowledgeRagService == null ? Optional.empty()
                    : knowledgeRagService.retrieve(
                    runUuid, actor.workspaceId(), actor.userId(),
                    "SYSTEM_ADMIN".equals(account.systemRole()),
                    retrievalQuery(history, userMessage),
                    new KnowledgeRagService.ToolProgressListener() {
                        @Override
                        public void onStarted(UUID toolCallId, String toolName) {
                            if (!send(emitter, ChatSseEvent.toolStarted(
                                    runId, sessionId, sequence.incrementAndGet(), traceId,
                                    toolCallId, toolName))) {
                                cancelDisconnectedRun(runUuid, runId, answer);
                            }
                        }

                        @Override
                        public void onCompleted(UUID toolCallId, String toolName,
                                                int resultCount, String model) {
                            if (!send(emitter, ChatSseEvent.retrievalCompleted(
                                    runId, sessionId, sequence.incrementAndGet(), traceId,
                                    toolCallId, toolName, resultCount, model))) {
                                cancelDisconnectedRun(runUuid, runId, answer);
                            }
                        }
                    });
            eventEvidence = projectEventEvidenceService == null ? Optional.empty()
                    : projectEventEvidenceService.retrieve(
                    runUuid, actor.workspaceId(), userMessage);
        }
        if (!sessionRegistry.isActive(runId)) return emitter;

        String evidenceAppendix = loopResult == null
                ? toolEvidence.map(ReleaseToolService.ToolEvidence::systemPromptAppendix).orElse("")
                + ragEvidence.map(KnowledgeRagService.RagEvidence::systemPromptAppendix).orElse("")
                + eventEvidence.map(ProjectEventEvidenceService.EventEvidence::systemPromptAppendix)
                .orElse("")
                : loopResult.systemPromptAppendix();
        List<String> citations = loopResult == null
                ? java.util.stream.Stream.of(
                toolEvidence.stream().flatMap(item -> item.sourceUrls().stream()),
                ragEvidence.stream().flatMap(item -> item.sourceUrls().stream()),
                eventEvidence.stream().flatMap(item -> item.sourceUrls().stream()))
                .flatMap(java.util.function.Function.identity()).distinct().toList()
                : loopResult.sourceUrls();
        List<ChatCitation> citationDetails = new java.util.ArrayList<>();
        if (loopResult != null) {
            citationDetails.addAll(loopResult.citations());
        }
        else {
            toolEvidence.ifPresent(evidenceItem -> {
                for (int index = 0; index < evidenceItem.sourceUrls().size(); index++) {
                    String url = evidenceItem.sourceUrls().get(index);
                    citationDetails.add(new ChatCitation(
                            "R" + (index + 1), "GitHub Release", url, null, null,
                            "GITHUB_RELEASE", null));
                }
            });
            ragEvidence.ifPresent(evidenceItem -> {
                if (!evidenceItem.citations().isEmpty()) {
                    citationDetails.addAll(evidenceItem.citations());
                    return;
                }
                for (int index = 0; index < evidenceItem.sourceUrls().size(); index++) {
                    String url = evidenceItem.sourceUrls().get(index);
                    citationDetails.add(new ChatCitation(
                            "S" + (index + 1), "官方项目文档", url, null, null,
                            "OFFICIAL_DOCUMENT", null));
                }
            });
            eventEvidence.ifPresent(evidenceItem -> citationDetails.addAll(evidenceItem.citations()));
        }
        final ModelUsage planningUsage = loopResult == null
                ? ModelUsage.unknown() : loopResult.planningUsage();

        String systemPrompt = guardrail.researchSystemPrompt()
                + (sources.providedOnly() ? "" : userMemoryStore.prompt(actor, 20)) + evidenceAppendix
                + sources.guidance() + sources.receipt();
        try {
            if (loopResult == null) {
                toolEvidence.ifPresent(evidenceItem ->
                        guardrail.verifyTrustedReleaseSources(evidenceItem.sourceUrls()));
                ragEvidence.ifPresent(evidenceItem ->
                        guardrail.verifyTrustedKnowledgeSources(evidenceItem.sourceUrls()));
                eventEvidence.ifPresent(evidenceItem ->
                        guardrail.verifyTrustedProjectEventSources(evidenceItem.sourceUrls()));
            }
            else {
                guardrail.verifyCitationSources(citationDetails);
            }
        }
        catch (P0ChatGuardrail.GuardrailViolation exception) {
            failRunSafely(runUuid, answer, exception.code());
            send(emitter, ChatSseEvent.error(
                    runId,
                    sessionId,
                    sequence.incrementAndGet(),
                    traceId,
                    exception.code()));
            sessionRegistry.complete(runId);
            emitter.complete();
            return emitter;
        }

        try {
            int outputTokens = agentLoopService == null || selected == null
                    ? modelProperties.maxOutputTokens() : agentLoopService.answerOutputTokens(selected);
            var session = streamingGateway.stream(
                    new ChatModelRequest(
                            systemPrompt,
                            researchPrompt,
                            modelProperties.temperature(),
                            outputTokens, selected),
                    new ChatStreamListener() {
                        @Override
                        public void onEvent(ChatStreamEvent event) {
                            if (event.type() == ChatStreamEventType.CONTENT_DELTA) {
                                answer.append(event.content());
                                if (!send(emitter, ChatSseEvent.delta(
                                        runId,
                                        sessionId,
                                        sequence.incrementAndGet(),
                                        traceId,
                                        event.content()))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                }
                                return;
                            }
                            String receipt = sources.receipt();
                            if (!receipt.isEmpty()) {
                                answer.append(receipt);
                                if (!send(emitter, ChatSseEvent.delta(runId, sessionId, sequence.incrementAndGet(),
                                        traceId, receipt))) {
                                    cancelDisconnectedRun(runUuid, runId, answer);
                                    return;
                                }
                            }
                            ModelUsage totalUsage = planningUsage.plus(event.usage());
                            ChatStreamEvent completedEvent = ChatStreamEvent.completed(
                                    event.provider(), event.model(), totalUsage,
                                    event.duration(), event.timeToFirstToken());
                            try {
                                chatRunStore.succeedRunWithCitations(
                                        runUuid,
                                        answer.toString(),
                                        completedEvent.provider(),
                                        completedEvent.model(),
                                        completedEvent.usage(),
                                        citationDetails,
                                        Instant.now());
                                settleCostSafely(runUuid, completedEvent);
                            }
                            catch (RuntimeException exception) {
                                LOGGER.error("Failed to persist successful run {}", runId, exception);
                                failRunSafely(runUuid, answer, "PERSISTENCE_ERROR");
                                send(emitter, ChatSseEvent.error(
                                        runId,
                                        sessionId,
                                        sequence.incrementAndGet(),
                                        traceId,
                                        "PERSISTENCE_ERROR"));
                                sessionRegistry.complete(runId);
                                emitter.complete();
                                return;
                            }
                            send(emitter, ChatSseEvent.completed(
                                    runId,
                                    sessionId,
                                    sequence.incrementAndGet(),
                                    traceId,
                                    completedEvent,
                                    citations,
                                    citationDetails));
                            sessionRegistry.complete(runId);
                            emitter.complete();
                        }

                        @Override
                        public void onError(ModelCallException exception) {
                            failRunSafely(runUuid, answer, exception.code().name());
                            send(emitter, ChatSseEvent.error(
                                    runId,
                                    sessionId,
                                    sequence.incrementAndGet(),
                                    traceId,
                                    exception.code().name()));
                            sessionRegistry.complete(runId);
                            emitter.complete();
                        }
                    });
            sessionRegistry.attach(runId, session);
        }
        catch (ModelCallException exception) {
            failRunSafely(runUuid, answer, exception.code().name());
            send(emitter, ChatSseEvent.error(
                    runId,
                    sessionId,
                    sequence.incrementAndGet(),
                    traceId,
                    exception.code().name()));
            sessionRegistry.complete(runId);
            emitter.complete();
        }
        return emitter;
    }

    private static AgentToolDefinition.AccessLevel toolAccess(
            String systemRole, String workspaceRole) {
        if ("SYSTEM_ADMIN".equals(systemRole)) {
            return AgentToolDefinition.AccessLevel.SYSTEM_ADMIN;
        }
        if ("OWNER".equals(workspaceRole)) {
            return AgentToolDefinition.AccessLevel.WORKSPACE_OWNER;
        }
        return AgentToolDefinition.AccessLevel.WORKSPACE_MEMBER;
    }

    private static String previousUserQuestions(List<ChatRunStore.StoredMessage> history) {
        return history.stream()
                .filter(message -> "USER".equals(message.role()))
                .map(ChatRunStore.StoredMessage::content)
                .reduce((ignored, latest) -> latest)
                .orElse("");
    }

    private static String retrievalQuery(List<ChatRunStore.StoredMessage> history,
                                         String currentQuestion) {
        String previous = previousUserQuestions(history);
        if (previous.isBlank() || !looksLikeFollowUp(currentQuestion)) {
            return currentQuestion;
        }
        String query = previous + "\n当前追问：" + currentQuestion;
        return query.length() <= 4_000 ? query : query.substring(query.length() - 4_000);
    }

    private static boolean looksLikeFollowUp(String question) {
        String normalized = question.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("这个") || normalized.contains("这些")
                || normalized.contains("它") || normalized.contains("上述")
                || normalized.contains("上一个") || normalized.contains("相比")
                || normalized.contains("继续") || normalized.contains("那它")
                || normalized.contains("this") || normalized.contains("that")
                || normalized.contains("it ");
    }

    private String toolErrorCode(GitHubToolErrorCode code) {
        return switch (code) {
            case RATE_LIMITED -> "TOOL_RATE_LIMITED";
            case TIMEOUT -> "TOOL_TIMEOUT";
            case VALIDATION_ERROR -> "TOOL_VALIDATION_ERROR";
            case TRANSIENT_REMOTE, INTERNAL_ERROR -> "TOOL_ERROR";
        };
    }

    private void cancelDisconnectedRun(UUID runUuid, String runId, StringBuffer answer) {
        if (!sessionRegistry.disconnect(runId)) {
            return;
        }
        try {
            if (agentLoopService != null) agentLoopService.releaseCost(runUuid, "CLIENT_DISCONNECTED");
            chatRunStore.cancelRun(runUuid, answer.toString(), Instant.now());
        }
        catch (RuntimeException exception) {
            LOGGER.error("Failed to persist disconnected run {}", runId, exception);
        }
    }

    private void failRunSafely(UUID runId, StringBuffer answer, String failureCode) {
        if (agentLoopService != null) agentLoopService.releaseCost(runId, failureCode);
        try {
            chatRunStore.failRun(runId, answer.toString(), failureCode, Instant.now());
        }
        catch (RuntimeException exception) {
            LOGGER.error("Failed to persist failed run {}", runId, exception);
        }
    }

    private void settleCostSafely(UUID runId, ChatStreamEvent event) {
        if (agentLoopService == null) return;
        try { agentLoopService.settleCost(runId, event.usage(), event.provider(), event.model()); }
        catch (RuntimeException exception) {
            LOGGER.error("Failed to settle Agent cost for run {}", runId, exception);
        }
    }

    @GetMapping(value = "/{runId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resume(
            @PathVariable String runId,
            @RequestParam(defaultValue = "0") long afterSequence,
            HttpServletRequest request) {
        UUID runUuid;
        try { runUuid = UUID.fromString(runId); }
        catch (IllegalArgumentException exception) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Agent run not found");
        }
        if (afterSequence < 0 || durableChatRuns == null || !durableChatRuns.enabled()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Agent run not found");
        }
        return durableChatRuns.open(CurrentAccount.actor(request), runUuid, afterSequence);
    }

    @GetMapping(value = "/{runId}/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<DurableChatStreamService.ReplayBatch> replayEvents(
            @PathVariable String runId,
            @RequestParam(defaultValue = "0") long afterSequence,
            HttpServletRequest request) {
        UUID runUuid;
        try { runUuid = UUID.fromString(runId); }
        catch (IllegalArgumentException exception) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Agent run not found");
        }
        if (afterSequence < 0 || durableChatRuns == null || !durableChatRuns.enabled()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Agent run not found");
        }
        return new ApiResponse<>(
                (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE),
                durableChatRuns.readBatch(
                        CurrentAccount.actor(request), runUuid, afterSequence));
    }

    private SseEmitter quickReply(
            UUID runId, UUID sessionId, String traceId,
            String answer, Instant startedAt) {
        Instant finishedAt = Instant.now();
        ModelUsage usage = ModelUsage.unknown();
        chatRunStore.succeedRunWithCitations(
                runId, answer, "insightops", "系统快捷回复",
                usage, List.of(), finishedAt);
        SseEmitter emitter = new SseEmitter(15_000L);
        send(emitter, ChatSseEvent.started(
                runId.toString(), sessionId, 1, traceId));
        send(emitter, ChatSseEvent.delta(
                runId.toString(), sessionId, 2, traceId, answer));
        send(emitter, ChatSseEvent.completed(
                runId.toString(), sessionId, 3, traceId,
                ChatStreamEvent.completed(
                        "insightops", "系统快捷回复", usage,
                        Duration.between(startedAt, finishedAt), Duration.ZERO),
                List.of(), List.of()));
        emitter.complete();
        return emitter;
    }

    @PostMapping("/{runId}/cancel")
    public ResponseEntity<ApiResponse<CancelStreamResult>> cancel(
            @PathVariable String runId,
            HttpServletRequest request) {
        UUID runUuid;
        try {
            runUuid = UUID.fromString(runId);
        }
        catch (IllegalArgumentException exception) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Agent run not found");
        }
        if (!chatRunStore.ownsRun(CurrentAccount.actor(request), runUuid)) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Agent run not found");
        }
        ActorContext actor = CurrentAccount.actor(request);
        boolean cancelled = durableChatRuns != null && durableChatRuns.enabled()
                && durableChatRuns.ownsWork(actor, runUuid)
                ? durableChatRuns.requestCancel(actor, runUuid)
                : sessionRegistry.cancel(runId);
        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        ApiResponse<CancelStreamResult> response = new ApiResponse<>(
                traceId,
                new CancelStreamResult(runId, cancelled));
        return new ResponseEntity<>(response, cancelled ? HttpStatus.OK : HttpStatus.NOT_FOUND);
    }

    private boolean send(SseEmitter emitter, ChatSseEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .id(Long.toString(event.sequence()))
                    .name(event.type())
                    .data(event));
            return true;
        }
        catch (IOException | IllegalStateException exception) {
            return false;
        }
    }

    public record ChatStreamRequest(
            @NotBlank(message = "message must not be blank")
            @Size(max = P0ChatGuardrail.MAX_INPUT_CHARACTERS, message = "message must not exceed {max} characters")
            String message,
            UUID sessionId,
            UUID resumeCheckpointId, @Size(max = 80) String modelChoice,
            @jakarta.validation.constraints.Pattern(regexp = "AUTO|PROVIDED|LOCAL|OPEN") String sourceScope) {

        public ChatStreamRequest(String message, UUID sessionId, UUID resumeCheckpointId, String modelChoice) {
            this(message, sessionId, resumeCheckpointId, modelChoice, null);
        }

        public ChatStreamRequest(String message, UUID sessionId, UUID resumeCheckpointId) {
            this(message, sessionId, resumeCheckpointId, null);
        }

        public ChatStreamRequest(String message) {
            this(message, null, null);
        }

        public ChatStreamRequest(String message, UUID sessionId) {
            this(message, sessionId, null);
        }
    }

    public record CancelStreamResult(String runId, boolean cancelled) {
    }

    public record ChatSseEvent(
            String type,
            String runId,
            UUID sessionId,
            long sequence,
            Instant timestamp,
            String traceId,
            String content,
            String provider,
            String model,
            ModelUsage usage,
            Long durationMs,
            Long timeToFirstTokenMs,
            String errorCode,
            String toolName,
            UUID toolCallId,
            Integer releaseCount,
            Integer retrievalCount,
            String retrievalModel,
            List<String> sources,
            List<ChatCitation> citations,
            OrchestrationSsePayload orchestration) {

        static ChatSseEvent started(String runId, UUID sessionId, long sequence, String traceId) {
            return new ChatSseEvent(
                    "started", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent delta(
                String runId, UUID sessionId, long sequence, String traceId, String content) {
            return new ChatSseEvent(
                    "delta", runId, sessionId, sequence, Instant.now(), traceId,
                    content, null, null, null, null, null, null,
                    null, null, null, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent completed(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                ChatStreamEvent event,
                List<String> sources,
                List<ChatCitation> citations) {
            return new ChatSseEvent(
                    "completed", runId, sessionId, sequence, Instant.now(), traceId,
                    null, event.provider(), event.model(), event.usage(),
                    event.duration().toMillis(),
                    event.timeToFirstToken() == null ? null : event.timeToFirstToken().toMillis(),
                    null, null, null, null, null, null, sources, citations, null);
        }

        static ChatSseEvent planPaused(
                String runId, UUID sessionId, long sequence, String traceId, UUID checkpointId) {
            return new ChatSseEvent(
                    "plan_paused", runId, sessionId, sequence, Instant.now(), traceId,
                    checkpointId.toString(), null, null, null, null, null, null,
                    null, null, null, null, null, List.of(), List.of(),
                    new OrchestrationSsePayload(
                            null, null, "PAUSED", null, null, null, null,
                            null, null, null, null, List.of(), null, null));
        }

        static ChatSseEvent cancelled(
                String runId, UUID sessionId, long sequence, String traceId) {
            return new ChatSseEvent(
                    "cancelled", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent error(
                String runId, UUID sessionId, long sequence, String traceId, String errorCode) {
            return new ChatSseEvent(
                    "error", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, errorCode,
                    null, null, null, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent toolStarted(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID toolCallId,
                String toolName) {
            return new ChatSseEvent(
                    "tool_started", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, null,
                    toolName, toolCallId, null, null, null, List.of(), List.of(), null);
        }
        static ChatSseEvent toolRetrying(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID toolCallId,
                String toolName,
                int nextAttempt,
                long delayMs,
                String errorCode) {
            String content = "第 " + nextAttempt + " 次尝试将在 "
                    + delayMs + " ms 后开始";
            return new ChatSseEvent(
                    "tool_retrying", runId, sessionId, sequence, Instant.now(), traceId,
                    content, null, null, null, null, null, errorCode,
                    toolName, toolCallId, null, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent approvalRequired(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID toolCallId,
                String toolName,
                UUID approvalId,
                Instant expiresAt,
                String summary) {
            String content = summary + "\n审批编号：" + approvalId
                    + "\n请前往“操作审批”页面确认；到期时间：" + expiresAt;
            return new ChatSseEvent(
                    "tool_approval_required", runId, sessionId, sequence,
                    Instant.now(), traceId, content, null, null, null,
                    null, null, null, toolName, toolCallId,
                    null, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent toolCompleted(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID toolCallId,
                String toolName,
                int releaseCount) {
            return new ChatSseEvent(
                    "tool_completed", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, null,
                    toolName, toolCallId, releaseCount, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent toolFailed(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID toolCallId,
                String toolName,
                String errorCode) {
            return new ChatSseEvent(
                    "tool_failed", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, errorCode,
                    toolName, toolCallId, null, null, null, List.of(), List.of(), null);
        }

        static ChatSseEvent planCreated(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID planId,
                int version,
                int maxNodes,
                int maxParallelism) {
            return new ChatSseEvent(
                    "plan_created", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, List.of(), List.of(),
                    new OrchestrationSsePayload(
                            planId.toString(), null, "ACTIVE", version, null,
                            maxNodes, maxParallelism, null, null, null, null,
                            List.of(), null, null));
        }

        static ChatSseEvent planNodeState(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID nodeId,
                String toolName,
                int round,
                String status,
                List<UUID> dependencyIds,
                String errorCode) {
            return new ChatSseEvent(
                    "plan_node_state", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, errorCode,
                    toolName, null, null, null, null, List.of(), List.of(),
                    new OrchestrationSsePayload(
                            null, nodeId.toString(), status, null, round,
                            null, null, null, null, null, null,
                            dependencyIds.stream().map(UUID::toString).toList(),
                            errorCode, null));
        }

        static ChatSseEvent budget(
                String type,
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                com.jundaodsj.insightops.agent.application.AgentOrchestrationStore.BudgetSnapshot budget) {
            return new ChatSseEvent(
                    type, runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, List.of(), List.of(),
                    new OrchestrationSsePayload(
                            null, null, budget.status(), null, null,
                            null, null, budget.usedNodes(), budget.usedToolAttempts(),
                            budget.usedModelTokens(), budget.estimatedCostCny(),
                            List.of(), null, budget.exhaustionReason()));
        }

        static ChatSseEvent retrievalCompleted(
                String runId,
                UUID sessionId,
                long sequence,
                String traceId,
                UUID toolCallId,
                String toolName,
                int resultCount,
                String model) {
            return new ChatSseEvent(
                    "tool_completed", runId, sessionId, sequence, Instant.now(), traceId,
                    null, null, null, null, null, null, null,
                    toolName, toolCallId, null, resultCount, model, List.of(), List.of(), null);
        }
    }

    public record OrchestrationSsePayload(
            String planId,
            String nodeId,
            String status,
            Integer version,
            Integer round,
            Integer maxNodes,
            Integer maxParallelism,
            Integer usedNodes,
            Integer usedToolAttempts,
            Long usedModelTokens,
            java.math.BigDecimal estimatedCostCny,
            List<String> dependencyIds,
            String errorCode,
            String exhaustionReason) {
    }
}
