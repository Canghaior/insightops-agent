package com.jundaodsj.insightops.server.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.conversation.application.ChatRunStore;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.infrastructure.config.ResearchModelCatalog;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore.Source;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore.Import;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore.Part;
import com.jundaodsj.insightops.server.chat.DurableChatRunCoordinator;
import com.jundaodsj.insightops.server.chat.ResearchScope;
import com.jundaodsj.insightops.server.chat.P0ChatGuardrail;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition.AccessLevel;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class RepositoryAnalysisService {
    public static final int MAX_BATCH_BYTES = 2 * 1024 * 1024;
    private static final String DEFAULT_QUESTION = "请梳理主要模块的职责、模块间依赖及关键调用链，给出源码位置。";
    private final RepositoryAnalysisStore repositories;
    private final RepositoryImportStore imports;
    private final ChatRunStore chatRuns;
    private final DurableChatRunCoordinator durableRuns;
    private final ResearchModelCatalog models;
    private final P0ChatGuardrail guardrail;
    private final ObjectMapper json;

    public RepositoryAnalysisService(RepositoryAnalysisStore repositories, RepositoryImportStore imports, ChatRunStore chatRuns,
            DurableChatRunCoordinator durableRuns, ResearchModelCatalog models, P0ChatGuardrail guardrail,
            ObjectMapper json) {
        this.repositories = repositories;
        this.imports = imports;
        this.chatRuns = chatRuns;
        this.durableRuns = durableRuns;
        this.models = models;
        this.guardrail = guardrail;
        this.json = json;
    }

    @Transactional
    public LaunchResult launch(ActorContext actor, boolean admin, AccessLevel access, UUID requestId,
            Source source, String focus, String modelChoice, String traceId) {
        String question = question(focus);
        String hash = requestHash(source, question, modelChoice);
        var previous = repositories.lockRequest(actor, requestId);
        if (previous.isPresent()) {
            var receipt = previous.get();
            if (!hash.equals(receipt.requestHash())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "文件或分析问题已变化，请重新发起。");
            }
            return new LaunchResult(receipt.runId(), true);
        }
        requireResearchAvailable();
        var snapshot = RepositorySnapshot.read(json, source);
        UUID runId = enqueue(actor, admin, access, snapshot.rootName(), snapshot.fileCount(), question, modelChoice, traceId);
        repositories.save(actor, runId, requestId, hash, source);
        return new LaunchResult(runId, false);
    }

    @Transactional
    public ImportStatus beginImport(ActorContext actor, UUID id, String rootName) {
        return beginSourceImport(actor, id, rootName, true);
    }

    ImportStatus beginSourceImport(ActorContext actor, UUID id, String rootName, boolean needsResearch) {
        if (!RepositorySnapshot.validSegment(rootName) || rootName.length() > 160) {
            throw new IllegalArgumentException("请选择有效的项目根目录。");
        }
        if (needsResearch) requireResearchAvailable();
        Import current = imports.begin(actor, id, rootName).orElseThrow(RepositoryAnalysisService::missingImport);
        if (!rootName.equals(current.rootName())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "所选根目录已变化，请重新选择项目。");
        }
        return status(current);
    }

    @Transactional
    public ImportStatus appendBatch(ActorContext actor, UUID id, int number, byte[] bytes) {
        if (number < 0 || bytes.length == 0) throw new IllegalArgumentException("项目文件批次无效。");
        if (bytes.length > MAX_BATCH_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "单批项目文件不能超过 2 MiB。");
        }
        Import current = imports.lock(actor, id).orElseThrow(RepositoryAnalysisService::missingImport);
        String hash = hash(bytes);
        if (number < current.nextBatch()) {
            if (imports.batchHash(id, number).filter(hash::equals).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "项目文件已变化，请重新选择目录。");
            }
            return status(current);
        }
        if (number != current.nextBatch() || current.runId() != null || current.projectId() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "导入批次顺序有误，请重试此次导入。");
        }
        List<Part> parts;
        try {
            parts = json.readerFor(new TypeReference<List<Part>>() {})
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(bytes);
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法解析项目文件批次。", exception);
        }
        if (parts == null || parts.isEmpty() || parts.size() > 256) {
            throw new IllegalArgumentException("单批需要包含 1 到 256 个文本片段。");
        }

        String path = current.pendingPath();
        int nextPart = current.nextPart();
        long completed = 0;
        for (Part part : parts) {
            if (part == null || !RepositorySnapshot.validSourcePath(part.path()) || part.content() == null
                    || part.content().length() > 128 * 1024 || part.content().indexOf('\r') >= 0
                    || part.content().codePoints().anyMatch(RepositorySnapshot::isUnsupportedText)) {
                throw new IllegalArgumentException("批次包含无法导入的路径或文本片段。");
            }
            if (path == null) path = part.path();
            if (!Objects.equals(path, part.path()) || part.index() != nextPart) {
                throw new IllegalArgumentException("同一个文件的文本片段必须按顺序导入。");
            }
            if (part.last()) {
                completed++;
                path = null;
                nextPart = 0;
            } else {
                nextPart++;
            }
        }
        try {
            imports.append(current, hash, parts, path, nextPart, completed);
        } catch (DuplicateKeyException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "批次包含重复的文件，请重新选择目录。", exception);
        }
        return new ImportStatus(current.nextBatch() + 1, current.fileCount() + completed);
    }

    @Transactional
    public LaunchResult finishImport(ActorContext actor, boolean admin, AccessLevel access, UUID id,
            int batchCount, String focus, String modelChoice, String traceId) {
        Import current = imports.lock(actor, id).orElseThrow(RepositoryAnalysisService::missingImport);
        String question = question(focus);
        String hash = hash((batchCount + "\n" + (modelChoice == null ? "" : modelChoice) + "\n" + question)
                .getBytes(StandardCharsets.UTF_8));
        if (current.runId() != null) {
            if (!hash.equals(current.launchHash())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "分析问题或模型已变化，请重新发起。");
            }
            return new LaunchResult(current.runId(), true);
        }
        if (current.projectId() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此导入已保存为项目源码，请从项目发起任务。");
        }
        if (current.nextBatch() != batchCount || current.pendingPath() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "还有文件没有传完，请继续导入。");
        }
        if (current.fileCount() == 0) throw new IllegalArgumentException("项目中没有可读取的文本文件。");
        requireResearchAvailable();
        UUID runId = enqueue(actor, admin, access, current.rootName(), current.fileCount(), question, modelChoice, traceId);
        imports.finish(current, runId, hash);
        return new LaunchResult(runId, false);
    }

    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 3_600_000L)
    public void expireAbandonedImports() {
        imports.expireBefore(Instant.now().minus(Duration.ofDays(1)));
    }

    void requireResearchAvailable() {
        if (!durableRuns.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前没有启用后台研究队列。");
        }
        if (models.available().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前没有可用的研究模型。");
        }
    }

    UUID enqueue(ActorContext actor, boolean admin, AccessLevel access, String rootName, long fileCount,
            String question, String modelChoice, String traceId) {
        var selected = models.resolve(modelChoice);
        String label = "整仓分析 · " + rootName + "\n" + question;
        String prompt = guardrail.contextualUserPrompt(List.of(), label)
                + "\n本次分析可读取 " + fileCount + " 个文本文件。";
        Instant now = Instant.now();
        UUID runId = UUID.randomUUID();
        UUID sessionId = chatRuns.startRun(actor, runId, null, traceId, label, now, selected);
        durableRuns.pin(actor, runId, ResearchScope.repository(label));
        durableRuns.enqueue(actor, runId, sessionId, traceId, admin, access, label, prompt, null, now);
        return runId;
    }

    String question(String value) {
        if (value == null || value.isBlank()) return DEFAULT_QUESTION;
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

    private static ImportStatus status(Import current) {
        return new ImportStatus(current.nextBatch(), current.fileCount());
    }

    private static ResponseStatusException missingImport() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "项目导入已失效，请重新开始。");
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public record ImportStatus(int nextBatch, long fileCount) {}

    public record LaunchResult(UUID runId, boolean duplicate) {}
}
