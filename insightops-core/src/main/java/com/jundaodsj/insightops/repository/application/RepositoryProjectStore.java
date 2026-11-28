package com.jundaodsj.insightops.repository.application;

import com.jundaodsj.insightops.identity.application.ActorContext;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RepositoryProjectStore {
    List<Project> list(ActorContext actor);

    Optional<Project> find(ActorContext actor, UUID id);

    boolean lock(ActorContext actor, UUID id);

    List<SavedImport> availableImports(ActorContext actor);

    void create(ActorContext actor, UUID id, String name);

    void assignVersion(ActorContext actor, UUID importId, UUID projectId, int version);

    Optional<RunReceipt> findRequest(UUID projectId, UUID requestId);

    void recordRun(UUID projectId, UUID importId, UUID runId, UUID requestId, String requestHash);

    List<Task> history(ActorContext actor, UUID projectId, int offset, int limit);

    Optional<BaselineLink> baseline(Project project);

    Optional<BaselineLink> latestBaseline(UUID projectId);

    void linkBaseline(Project project, BaselineLink link);

    record BaselineLink(UUID systemId, UUID baselineId, Instant capturedAt) {}

    record Project(UUID id, String name, UUID importId, String rootName, int version, long fileCount,
                   Instant importedAt) {}

    record SavedImport(UUID id, UUID runId, String rootName, long fileCount, Instant importedAt) {}

    record RunReceipt(UUID runId, String requestHash) {}

    record Task(UUID runId, String question, String status, int version, Instant createdAt) {}
}
