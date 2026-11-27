package com.jundaodsj.insightops.repository.application;

import com.jundaodsj.insightops.identity.application.ActorContext;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RepositoryImportStore {
    Optional<Import> begin(ActorContext actor, UUID id, String rootName);

    Optional<Import> lock(ActorContext actor, UUID id);

    Optional<String> batchHash(UUID id, int number);

    void append(Import current, String hash, List<Part> parts, String pendingPath, int nextPart, long completed);

    void finish(Import current, UUID runId, String launchHash);

    void expireBefore(Instant cutoff);

    Optional<Import> findForRun(ActorContext actor, UUID runId, UUID checkpointId);

    Optional<Import> findInSession(ActorContext actor, UUID sessionId);

    List<FileHeader> files(Import source);

    List<Match> search(Import source, String query, String prefix, int offset, int limit);

    List<Line> read(Import source, String path, int startLine, int endLine);

    record Import(UUID id, String rootName, int nextBatch, String pendingPath, int nextPart,
                  long fileCount, UUID runId, String launchHash, UUID projectId) {}

    record Part(String path, int index, boolean last, String content) {}

    record FileHeader(String path, String mavenPom) {}

    record Match(String path, int line, String text, boolean partialLine) {}

    record Line(int number, String text, boolean partialLine) {}
}
