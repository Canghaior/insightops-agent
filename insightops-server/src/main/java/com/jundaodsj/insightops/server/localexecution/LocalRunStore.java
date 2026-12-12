package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.identity.application.ActorContext;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

final class LocalRunStore {
    enum Status { QUEUED, ANALYZING, BASELINE, EDITING, TESTING, SUCCEEDED, FAILED, BLOCKED, CANCELLED, INTERRUPTED }

    record Continuation(UUID runId, String patchSha256, int round) {}
    record ContinueCommand(UUID requestId, String instruction, String modelChoice) {
        Command next(Run parent) {
            Command origin = parent.input();
            var continuation = new Continuation(parent.id(), parent.patchSha256(), origin.round() + 1);
            return new Command(requestId, origin.workspace(), origin.sourceRevision(),
                    modelChoice == null || modelChoice.isBlank() ? origin.modelChoice() : modelChoice,
                    instruction == null || instruction.isBlank() ? origin.instruction() : instruction,
                    origin.writeScopes(), origin.buildPlan(), continuation);
        }
    }

    record Command(UUID requestId, String workspace, String sourceRevision, String modelChoice,
                   String instruction, List<String> writeScopes,
                   @JsonInclude(JsonInclude.Include.NON_NULL) LocalBuildPlan buildPlan,
                   @JsonInclude(JsonInclude.Include.NON_NULL) Continuation continuation) {
        LocalBuildPlan effectivePlan() { return buildPlan == null ? LocalBuildPlan.ALL : buildPlan; }
        int round() { return continuation == null ? 1 : continuation.round(); }
    }

    record Run(UUID id, UUID reportId, UUID taskVersionId, UUID actorId, UUID workspaceId, UUID baselineId,
               Integer baselineVersion, String pomSha256,
               @JsonInclude(JsonInclude.Include.NON_NULL) LocalToolchainSnapshot toolchainSnapshot,
               Command input, Status status, Instant createdAt, Instant updatedAt,
               Instant finishedAt, boolean cancelRequested, String note, UUID verificationId, String patchSha256) {
        boolean finished() { return finishedAt != null; }
        @JsonProperty("canContinue")
        boolean canContinue() {
            return finished() && patchSha256 != null && (status == Status.SUCCEEDED || status == Status.FAILED);
        }
    }

    record Event(long sequence, String type, String message, Map<String, Object> details, Instant createdAt) {}
    record Detail(Run run, List<Event> events, LocalVerification verification,
                  @com.fasterxml.jackson.annotation.JsonIgnore String verificationDocument) {}

    private static final String SCOPE = "report_id = :report AND task_version_id = :task AND actor_id = :actor AND workspace_id = :workspace";
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RowMapper<Run> mapper = (r, row) -> new Run(uuid(r, "id"), uuid(r, "report_id"),
            uuid(r, "task_version_id"), uuid(r, "actor_id"), uuid(r, "workspace_id"), uuid(r, "baseline_id"),
            r.getObject("baseline_version", Integer.class), r.getString("pom_sha256"),
            readToolchainSnapshot(r.getString("toolchain_snapshot")), read(r.getString("input"), Command.class),
            Status.valueOf(r.getString("status")), instant(r, "created_at"), instant(r, "updated_at"),
            instant(r, "finished_at"), r.getBoolean("cancel_requested"), r.getString("note"),
            uuid(r, "verification_id"), r.getString("patch_sha256"));

    LocalRunStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    boolean insert(UUID id, ActorContext actor, UUID report, UUID task, UUID baseline, Integer baselineVersion,
                   String pomSha, LocalToolchainSnapshot toolchainSnapshot, Command input) {
        return jdbc.sql("""
                INSERT INTO local_engineering_run (id, report_id, task_version_id, actor_id, workspace_id, request_id,
                    baseline_id, baseline_version, pom_sha256, toolchain_snapshot, input, status)
                VALUES (:id, :report, :task, :actor, :workspace, :request, :baseline, :version, :pom,
                    cast(:toolchain as jsonb), cast(:input as jsonb), 'QUEUED') ON CONFLICT DO NOTHING
                """).param("id", id).param("report", report).param("task", task).param("actor", actor.userId())
                .param("workspace", actor.workspaceId()).param("request", input.requestId()).param("baseline", baseline)
                .param("version", baselineVersion).param("pom", pomSha)
                .param("toolchain", toolchainSnapshot == null ? null : write(toolchainSnapshot))
                .param("input", write(input)).update() == 1;
    }

    private LocalToolchainSnapshot readToolchainSnapshot(String value) {
        return value == null ? null : read(value, LocalToolchainSnapshot.class);
    }

    List<Run> list(ActorContext actor, UUID report, UUID task) {
        return scoped(" ORDER BY created_at DESC LIMIT 30", actor, report, task).query(mapper).list();
    }

    Optional<Run> request(ActorContext actor, UUID report, UUID task, UUID requestId) {
        return scoped(" AND request_id = :request", actor, report, task).param("request", requestId).query(mapper).optional();
    }

    Optional<Run> find(ActorContext actor, UUID report, UUID task, UUID id) {
        return scoped(" AND id = :id", actor, report, task).param("id", id).query(mapper).optional();
    }

    private JdbcClient.StatementSpec scoped(String suffix, ActorContext actor, UUID report, UUID task) {
        return jdbc.sql("SELECT * FROM local_engineering_run WHERE " + SCOPE + suffix).param("report", report)
                .param("task", task).param("actor", actor.userId()).param("workspace", actor.workspaceId());
    }

    List<UUID> active() {
        return jdbc.sql("SELECT id FROM local_engineering_run WHERE finished_at IS NULL").query(UUID.class).list();
    }

    void stage(UUID id, Status status, String note) {
        jdbc.sql("UPDATE local_engineering_run SET status = :status, note = :note, updated_at = clock_timestamp() " +
                        "WHERE id = :id AND finished_at IS NULL")
                .param("status", status.name()).param("note", note).param("id", id).update();
    }

    boolean cancel(UUID id) {
        return jdbc.sql("UPDATE local_engineering_run SET cancel_requested = TRUE, updated_at = clock_timestamp() " +
                        "WHERE id = :id AND finished_at IS NULL AND NOT cancel_requested").param("id", id).update() == 1;
    }

    boolean finish(UUID id, Status status, String note, UUID verification, String patch, boolean honorCancellation) {
        return jdbc.sql("""
                UPDATE local_engineering_run SET status = :status, note = :note, finished_at = clock_timestamp(),
                    updated_at = clock_timestamp(), verification_id = :verification, patch_sha256 = :patch
                WHERE id = :id AND finished_at IS NULL AND (NOT :honor OR NOT cancel_requested)
                """).param("status", status.name()).param("note", note).param("verification", verification)
                .param("patch", patch).param("id", id).param("honor", honorCancellation).update() == 1;
    }

    void event(UUID id, String type, String message, Object details) {
        jdbc.sql("""
                INSERT INTO local_engineering_event (run_id, event_type, message, details)
                    VALUES (:id, :type, :message, cast(:details as jsonb))
                """).param("id", id).param("type", type).param("message", message).param("details", write(details)).update();
    }

    List<Event> events(UUID id) {
        return events(id, "");
    }

    List<Event> branchEvents(UUID id) {
        return events(id, " AND event_type IN ('GIT_CHANGE_PLANNED','GIT_CHANGE_FINISHED')");
    }

    <T> Optional<T> worktreeRecord(UUID run, String type, UUID preview, Class<T> result) {
        String filter = preview == null ? "" : " AND details->>'previewId' = :preview";
        var query = jdbc.sql("SELECT details FROM local_engineering_event WHERE run_id = :run AND event_type = :type" +
                filter + " ORDER BY sequence DESC LIMIT 1").param("run", run).param("type", type);
        if (preview != null) query.param("preview", preview.toString());
        return query.query((row, index) -> read(row.getString("details"), result)).optional();
    }

    LocalVerification verification(Run run) {
        return LocalVerification.inspect(run, pin(run), json);
    }

    Detail detail(Run run) {
        var pin = pin(run);
        return new Detail(run, events(run.id()), LocalVerification.inspect(run, pin, json),
                pin == null ? null : pin.document());
    }

    private LocalVerification.Pin pin(Run run) {
        return jdbc.sql("""
                SELECT required_stage, evidence_sha256, evidence FROM local_task_verification
                 WHERE report_id = :report AND task_version_id = :task
                """).param("report", run.reportId()).param("task", run.taskVersionId())
                .query((r, i) -> new LocalVerification.Pin(LocalVerification.Stage.valueOf(r.getString(1)),
                        r.getString(2), r.getString(3))).optional().orElse(null);
    }

    boolean passedCandidate(UUID id, String sha) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM (
                    SELECT details FROM local_engineering_event
                    WHERE run_id = :id AND event_type = 'BUILD'
                    AND details->>'build' LIKE 'candidate-%' AND details->>'sourcePatchSha256' = :sha
                    ORDER BY sequence DESC LIMIT 1
                ) latest WHERE details->>'passed' = 'true' AND details->>'end' = 'EXITED'
                    AND details->>'exitCode' = '0' AND details->>'issue' = ''
                    AND details->'counts'->>'passed' ~ '^[1-9][0-9]*$'
                    AND details->'counts'->>'errors' = '0' AND details->'counts'->>'failures' = '0')
                """).param("id", id).param("sha", sha).query(Boolean.class).single();
    }

    private List<Event> events(UUID id, String filter) {
        return jdbc.sql("SELECT * FROM local_engineering_event WHERE run_id = :id" + filter + " ORDER BY sequence")
                .param("id", id).query((r, row) -> new Event(r.getLong("sequence"), r.getString("event_type"),
                        r.getString("message"), readDetails(r.getString("details")), instant(r, "created_at"))).list();
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法保存本地执行记录。", e); }
    }

    private <T> T read(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法读取本地执行记录。", e); }
    }

    Map<String, Object> readDetails(String value) {
        // JSONB stores decimal seconds exactly. A Double round trip loses receipt nanoseconds.
        try { return json.readerFor(new TypeReference<Map<String, Object>>() {})
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法读取本地工具和模型记录。", e); }
    }

    private static UUID uuid(ResultSet row, String field) throws SQLException { return row.getObject(field, UUID.class); }

    private static Instant instant(ResultSet row, String field) throws SQLException {
        OffsetDateTime time = row.getObject(field, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
}
