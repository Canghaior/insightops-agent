package com.jundaodsj.insightops.server.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.conversation.application.ChatRunStore;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.infrastructure.config.ResearchModelCatalog;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore.Source;
import com.jundaodsj.insightops.server.chat.DurableChatRunCoordinator;
import com.jundaodsj.insightops.server.chat.P0ChatGuardrail;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition.AccessLevel;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class RepositoryAnalysisService {
    private static final String DEFAULT_QUESTION = "请梳理主要模块的职责、模块间依赖及关键调用链，给出源码位置。";
    private final RepositoryAnalysisStore repositories;
    private final ChatRunStore chatRuns;
    private final DurableChatRunCoordinator durableRuns;
    private final ResearchModelCatalog models;
    private final P0ChatGuardrail guardrail;
    private final ObjectMapper json;

    public RepositoryAnalysisService(RepositoryAnalysisStore repositories, ChatRunStore chatRuns,
            DurableChatRunCoordinator durableRuns, ResearchModelCatalog models, P0ChatGuardrail guardrail,
            ObjectMapper json) {
        this.repositories = repositories;
        this.chatRuns = chatRuns;
        this.durableRuns = durableRuns;
        this.models = models;
        this.guardrail = guardrail;
        this.json = json;
    }

    @Transactional
    public LaunchResult launch(ActorContext actor, boolean admin, AccessLevel access, UUID requestId,
            Source source, String focus, String modelChoice, String traceId) {
        String question = focus == null || focus.isBlank() ? DEFAULT_QUESTION : normalizeFocus(focus);
        String hash = requestHash(source, question, modelChoice);
        var previous = repositories.lockRequest(actor, requestId);
        if (previous.isPresent()) {
            var receipt = previous.get();
            if (!hash.equals(receipt.requestHash())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "文件或分析问题已变化，请重新发起。");
            }
            return new LaunchResult(receipt.runId(), true);
        }
        if (!durableRuns.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前没有启用后台研究队列。");
        }
        if (models.available().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前没有可用的研究模型。");
        }
        var selected = models.resolve(modelChoice);
        var snapshot = RepositorySnapshot.read(json, source);
        String label = "整仓分析 · " + snapshot.rootName() + "\n" + question;
        String prompt = guardrail.contextualUserPrompt(List.of(), label)
                + "\n本次上传了 " + snapshot.fileCount() + " 个文本文件。";
        Instant now = Instant.now();
        UUID runId = UUID.randomUUID();
        UUID sessionId = chatRuns.startRun(actor, runId, null, traceId, label, now, selected);
        repositories.save(actor, runId, requestId, hash, source);
        durableRuns.enqueue(actor, runId, sessionId, traceId, admin, access, label, prompt, null, now);
        return new LaunchResult(runId, false);
    }

    private String normalizeFocus(String value) {
        try {
            return guardrail.normalizeInput(value);
        } catch (P0ChatGuardrail.GuardrailViolation exception) {
            throw new IllegalArgumentException("分析问题包含无效字符或超出长度上限。", exception);
        }
    }

    private static String requestHash(Source source, String focus, String modelChoice) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            String label = source.rootName() + "\n" + (modelChoice == null ? "" : modelChoice) + "\n" + focus + "\n";
            digest.update(label.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest(source.compressedFiles()));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public record LaunchResult(UUID runId, boolean duplicate) {}
}
