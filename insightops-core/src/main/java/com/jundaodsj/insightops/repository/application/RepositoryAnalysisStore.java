package com.jundaodsj.insightops.repository.application;

import com.jundaodsj.insightops.identity.application.ActorContext;

import java.util.Optional;
import java.util.UUID;

public interface RepositoryAnalysisStore {
    Optional<Receipt> lockRequest(ActorContext actor, UUID requestId);

    void save(ActorContext actor, UUID runId, UUID requestId, String requestHash, Source source);

    Optional<Source> findSource(ActorContext actor, UUID runId);

    Optional<Source> findSourceFromCheckpoint(ActorContext actor, UUID checkpointId);

    Optional<Source> findInSession(ActorContext actor, UUID sessionId);

    record Receipt(UUID runId, String requestHash) {}

    record Source(String rootName, byte[] compressedFiles) {}
}
