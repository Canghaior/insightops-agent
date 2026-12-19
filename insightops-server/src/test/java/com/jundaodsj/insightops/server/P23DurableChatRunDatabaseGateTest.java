package com.jundaodsj.insightops.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.conversation.application.DurableChatRunStore;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.infrastructure.config.DeepSeekModelProperties;
import com.jundaodsj.insightops.infrastructure.config.ResearchModelCatalog;
import com.jundaodsj.insightops.infrastructure.persistence.JdbcChatRunStore;
import com.jundaodsj.insightops.infrastructure.persistence.JdbcDurableChatRunStore;
import com.jundaodsj.insightops.infrastructure.persistence.JdbcRepositoryAnalysisStore;
import com.jundaodsj.insightops.infrastructure.persistence.JdbcRepositoryImportStore;
import com.jundaodsj.insightops.infrastructure.persistence.JdbcRepositoryProjectStore;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore;
import com.jundaodsj.insightops.server.chat.DurableChatRunCoordinator;
import com.jundaodsj.insightops.server.chat.DurableChatRunProperties;
import com.jundaodsj.insightops.server.chat.P0ChatGuardrail;
import com.jundaodsj.insightops.server.repository.RepositoryAnalysisService;
import com.jundaodsj.insightops.server.repository.RepositoryProjectService;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition.AccessLevel;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "INSIGHTOPS_CHAIN_GATE", matches = "true")
class P23DurableChatRunDatabaseGateTest {

    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final ActorContext ACTOR = new ActorContext(USER, WORKSPACE);
    private static final String SCHEMA = "p23_gate_" + UUID.randomUUID().toString().replace("-", "");

    private static String databaseUrl;
    private static String username;
    private static String password;
    private static DataSource dataSource;
    private static TransactionTemplate transactions;

    @BeforeAll
    static void migrate() throws Exception {
        databaseUrl = environment("DB_URL", "jdbc:postgresql://localhost:55432/insightops");
        username = environment("DB_USERNAME", "insightops");
        password = environment("DB_PASSWORD", "insightops_dev");
        DriverManagerDataSource root = new DriverManagerDataSource(databaseUrl, username, password);
        try (Connection connection = root.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("create extension if not exists vector with schema public");
        }
        String schemaUrl = databaseUrl + (databaseUrl.contains("?") ? "&" : "?")
                + "currentSchema=" + SCHEMA;
        dataSource = new DriverManagerDataSource(schemaUrl, username, password);
        var result = Flyway.configure().dataSource(dataSource).schemas(SCHEMA)
                .defaultSchema(SCHEMA).createSchemas(true)
                .locations("classpath:db/migration").load().migrate();
        assertThat(result.migrationsExecuted).isEqualTo(64);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @AfterAll
    static void cleanup() throws Exception {
        if (databaseUrl == null) return;
        DriverManagerDataSource root = new DriverManagerDataSource(databaseUrl, username, password);
        try (Connection connection = root.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("drop schema if exists " + SCHEMA + " cascade");
        }
    }

    @Test
    void resumesARepositoryImportAndReadsAssembledFilesFromItsOwnedRun() {
        JdbcClient jdbc = JdbcClient.create(dataSource);
        var imports = new JdbcRepositoryImportStore(jdbc, new JdbcTemplate(dataSource));
        var service = repositoryAnalysis(jdbc, imports);

        UUID id = UUID.randomUUID();
        String trace = "p23-import-" + id;
        String path = "src/Warehouse.java";
        var first = """
                [{"path":"src/Warehouse.java","index":0,"last":false,"content":"package demo;\\nvoid re"}]
                """.getBytes(StandardCharsets.UTF_8);
        var second = """
                [{"path":"src/Warehouse.java","index":1,"last":true,"content":"ceive() {}\\n"},
                 {"path":"pom.xml","index":0,"last":true,"content":"<project/>"}]
                """.getBytes(StandardCharsets.UTF_8);
        var other = new ActorContext(UUID.randomUUID(), WORKSPACE);
        try {
            assertThat(tx(() -> service.beginImport(ACTOR, id, "warehouse")))
                    .isEqualTo(new RepositoryAnalysisService.ImportStatus(0, 0));
            var partial = tx(() -> service.appendBatch(ACTOR, id, 0, first));
            assertThat(partial).isEqualTo(new RepositoryAnalysisService.ImportStatus(1, 0));
            assertThat(tx(() -> service.appendBatch(ACTOR, id, 0, first))).isEqualTo(partial);
            assertThatThrownBy(() -> tx(() -> service.appendBatch(ACTOR, id, 0, second)))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
            assertThatThrownBy(() -> tx(() -> service.finishImport(ACTOR, false, AccessLevel.WORKSPACE_MEMBER,
                    id, 1, "", "gpt-6.2-astra", trace)))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
            assertThatThrownBy(() -> tx(() -> service.appendBatch(other, id, 1, second)))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
            assertThat(tx(() -> service.appendBatch(ACTOR, id, 1, second)))
                    .isEqualTo(new RepositoryAnalysisService.ImportStatus(2, 2));
            var result = tx(() -> service.finishImport(ACTOR, false, AccessLevel.WORKSPACE_MEMBER,
                    id, 2, "", "gpt-6.2-astra", trace));
            assertThat(result.duplicate()).isFalse();
            assertThat(tx(() -> service.finishImport(ACTOR, false, AccessLevel.WORKSPACE_MEMBER,
                    id, 2, "", "gpt-6.2-astra", trace)))
                    .isEqualTo(new RepositoryAnalysisService.LaunchResult(result.runId(), true));

            var imported = imports.findForRun(ACTOR, result.runId(), null).orElseThrow();
            assertThat(imports.findForRun(other, result.runId(), null)).isEmpty();
            UUID session = jdbc.sql("select session_id from agent_run where id=:run")
                    .param("run", result.runId()).query(UUID.class).single();
            assertThat(imports.findInSession(ACTOR, session)).contains(imported);
            assertThat(imports.findInSession(other, session)).isEmpty();
            assertThat(imports.findInSession(ACTOR, UUID.randomUUID())).isEmpty();
            assertThat(imports.files(imported)).containsExactly(
                    new RepositoryImportStore.FileHeader("pom.xml", "<project/>"),
                    new RepositoryImportStore.FileHeader(path, null));
            assertThat(imports.read(imported, path, 2, 3))
                    .containsExactly(new RepositoryImportStore.Line(2, "void receive() {}", false));
            assertThat(imports.search(imported, "RECEIVE", "src", 0, 33))
                    .containsExactly(new RepositoryImportStore.Match(path, 2, "void receive() {}", false));
            assertThat(imports.search(imported, "receive", "other", 0, 33)).isEmpty();
            assertThat(jdbc.sql("select count(*) from repository_import_piece where import_id=:id")
                    .param("id", id).query(Long.class).single()).isZero();
        } finally {
            jdbc.sql("delete from agent_run where trace_id=:trace").param("trace", trace).update();
        }
        assertThat(tx(() -> imports.lock(ACTOR, id))).isEmpty();
    }

    @Test
    void reusesAnExistingRepositoryImportAndPinsEveryTaskToItsVersion() {
        JdbcClient jdbc = JdbcClient.create(dataSource);
        var imports = new JdbcRepositoryImportStore(jdbc, new JdbcTemplate(dataSource));
        var analysis = repositoryAnalysis(jdbc, imports);
        var projects = new RepositoryProjectService(new JdbcRepositoryProjectStore(jdbc), imports, analysis);
        UUID originalImport = UUID.randomUUID(), updatedImport = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        var other = new ActorContext(UUID.randomUUID(), WORKSPACE);
        var access = AccessLevel.WORKSPACE_MEMBER;
        String model = "gpt-6.2-astra";
        String path = "src/Warehouse.java";
        byte[] first = """
                [{"path":"src/Warehouse.java","index":0,"last":true,"content":"class Warehouse {}"}]
                """.getBytes(StandardCharsets.UTF_8);
        byte[] second = """
                [{"path":"src/Warehouse.java","index":0,"last":true,"content":"class Warehouse { int capacity; }"}]
                """.getBytes(StandardCharsets.UTF_8);

        transactions.executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            analysis.beginImport(ACTOR, originalImport, "warehouse");
            analysis.appendBatch(ACTOR, originalImport, 0, first);
            var original = analysis.finishImport(ACTOR, false, access, originalImport, 1, "existing task", model,
                    "original-" + originalImport);
            assertThat(projects.availableImports(ACTOR)).anyMatch(source -> source.id().equals(originalImport));
            assertThat(projects.availableImports(other)).isEmpty();

            var project = projects.create(ACTOR, originalImport, "Warehouse");
            UUID projectId = project.id();
            assertThat(project.version()).isEqualTo(1);
            assertThat(project.importId()).isEqualTo(originalImport);
            assertThat(projects.create(ACTOR, originalImport, "Warehouse")).isEqualTo(project);
            assertThat(projects.list(other)).isEmpty();
            assertThatThrownBy(() -> projects.detail(other, projectId, 0))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
            assertThat(projects.detail(ACTOR, projectId, 0).tasks()).extracting(task -> task.runId())
                    .containsExactly(original.runId());

            var firstTask = projects.launch(ACTOR, false, access, projectId, requestId, 1, "inspect", model,
                    "first-" + requestId);
            UUID session = jdbc.sql("select session_id from agent_run where id=:run")
                    .param("run", firstTask.runId()).query(UUID.class).single();

            projects.beginUpdate(ACTOR, projectId, updatedImport, "warehouse");
            analysis.appendBatch(ACTOR, updatedImport, 0, second);
            var updated = projects.publishUpdate(ACTOR, projectId, updatedImport, 1, 1);
            assertThat(updated.version()).isEqualTo(2);
            assertThat(projects.publishUpdate(ACTOR, projectId, updatedImport, 1, 1)).isEqualTo(updated);
            assertThatThrownBy(() -> analysis.appendBatch(ACTOR, updatedImport, 1, first))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

            assertThat(projects.launch(ACTOR, false, access, projectId, requestId, 1, "inspect", model,
                    "duplicate-" + requestId)).isEqualTo(new RepositoryAnalysisService.LaunchResult(firstTask.runId(), true));
            assertThatThrownBy(() -> projects.launch(ACTOR, false, access, projectId, UUID.randomUUID(), 1,
                    "stale", model, "stale-" + requestId)).isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("409");
            UUID secondRequest = UUID.randomUUID();
            var secondTask = projects.launch(ACTOR, false, access, projectId, secondRequest, 2, "review",
                    model, "second-" + secondRequest);

            imports.expireBefore(Instant.now().plus(Duration.ofDays(1)));
            assertThat(projects.detail(ACTOR, projectId, 0).tasks()).extracting(task -> task.version())
                    .containsExactly(2, 1, 1);
            var v1 = imports.findForRun(ACTOR, firstTask.runId(), null).orElseThrow();
            var v2 = imports.findForRun(ACTOR, secondTask.runId(), null).orElseThrow();
            assertThat(v1.id()).isEqualTo(originalImport);
            assertThat(v2.id()).isEqualTo(updatedImport);
            assertThat(imports.findInSession(ACTOR, session)).contains(v1);
            assertThat(imports.findForRun(other, secondTask.runId(), null)).isEmpty();
            assertThat(imports.read(v1, path, 1, 1))
                    .containsExactly(new RepositoryImportStore.Line(1, "class Warehouse {}", false));
            assertThat(imports.read(v2, path, 1, 1))
                    .containsExactly(new RepositoryImportStore.Line(1, "class Warehouse { int capacity; }", false));
        });
    }

    private static RepositoryAnalysisService repositoryAnalysis(JdbcClient jdbc, JdbcRepositoryImportStore imports) {
        var json = new ObjectMapper().findAndRegisterModules();
        var properties = new DurableChatRunProperties();
        properties.setEnabled(true);
        var runs = new DurableChatRunCoordinator(new JdbcDurableChatRunStore(jdbc), null, properties, json);
        var catalog = new ResearchModelCatalog(new DeepSeekModelProperties(false, "https://api.deepseek.com",
                "deepseek-v4-flash", false, 0.2, 4096, 4, 90, 2, false), "test", "", "gpt-6.2-astra");
        return new RepositoryAnalysisService(new JdbcRepositoryAnalysisStore(jdbc), imports,
                new JdbcChatRunStore(jdbc, null, json), runs, catalog, new P0ChatGuardrail(), json);
    }

    @Test
    void reclaimsExpiredRunRestoresCheckpointAndFencesTheOldWorker() {
        JdbcClient jdbc = JdbcClient.create(dataSource);
        JdbcDurableChatRunStore store = new JdbcDurableChatRunStore(jdbc);
        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID planId = UUID.randomUUID();
        UUID checkpointId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        UUID toolCallId = UUID.randomUUID();
        UUID nodeId = UUID.randomUUID();
        Instant started = Instant.parse("2026-08-22T10:00:00Z");

        jdbc.sql("""
                        insert into conversation_session
                            (id, workspace_id, owner_user_id, title, status, created_at, updated_at)
                        values (:id, :workspaceId, :userId, 'P2.3 gate', 'ACTIVE', :now, :now)
                        """).param("id", sessionId).param("workspaceId", WORKSPACE)
                .param("userId", USER).param("now", Timestamp.from(started)).update();
        jdbc.sql("""
                        insert into agent_run
                            (id, workspace_id, owner_user_id, session_id, trace_id, status,
                             question, started_at, created_at)
                        values (:id, :workspaceId, :userId, :sessionId, :traceId, 'RUNNING',
                                'durable chat gate', :now, :now)
                        """).param("id", runId).param("workspaceId", WORKSPACE)
                .param("userId", USER).param("sessionId", sessionId)
                .param("traceId", "p23-db-" + runId).param("now", Timestamp.from(started)).update();

        tx(() -> {
            store.enqueue(new DurableChatRunStore.WorkDraft(
                            runId, WORKSPACE, USER, sessionId, "p23-db-" + runId,
                            true, "SYSTEM_ADMIN", "question", "context", null, 3, started),
                    "{\"type\":\"started\"}");
            return null;
        });
        assertThat(store.queueSnapshot(started.plusSeconds(1)))
                .isEqualTo(new DurableChatRunStore.QueueSnapshot(1, 0, 0, 1, 0));
        DurableChatRunStore.WorkLease first = tx(() -> store.claim(
                "server-a", 1, 3, Duration.ofSeconds(30), started).getFirst());
        assertThat(store.queueSnapshot(started.plusSeconds(10)))
                .isEqualTo(new DurableChatRunStore.QueueSnapshot(0, 1, 0, 0, 10));

        jdbc.sql("""
                        insert into agent_plan (id, run_id, version, status, max_parallelism, created_at)
                        values (:id, :runId, 1, 'ACTIVE', 1, :now)
                        """).param("id", planId).param("runId", runId)
                .param("now", Timestamp.from(started.plusSeconds(1))).update();
        jdbc.sql("""
                        insert into agent_step
                            (id, run_id, step_no, step_type, status, input_payload, started_at, created_at)
                        values (:id, :runId, 1, 'TOOL', 'RUNNING', '{}'::jsonb, :now, :now)
                        """).param("id", stepId).param("runId", runId)
                .param("now", Timestamp.from(started.plusSeconds(1))).update();
        jdbc.sql("""
                        insert into tool_call
                            (id, run_id, step_id, tool_name, status, idempotency_key,
                             request_payload, created_at)
                        values (:id, :runId, :stepId, 'knowledge_hybrid_search', 'RUNNING',
                                :key, '{}'::jsonb, :now)
                        """).param("id", toolCallId).param("runId", runId)
                .param("stepId", stepId).param("key", "p23-" + runId)
                .param("now", Timestamp.from(started.plusSeconds(1))).update();
        jdbc.sql("""
                        insert into agent_plan_node
                            (id, plan_id, run_id, provider_tool_call_id, plan_round, position,
                             tool_name, risk_level, required, status, input_payload, tool_call_id,
                             started_at, created_at, updated_at)
                        values (:id, :planId, :runId, 'provider-call', 1, 1,
                                'knowledge_hybrid_search', 'READ_ONLY', true, 'RUNNING',
                                '{}'::jsonb, :toolCallId, :now, :now, :now)
                        """).param("id", nodeId).param("planId", planId).param("runId", runId)
                .param("toolCallId", toolCallId).param("now", Timestamp.from(started.plusSeconds(1))).update();
        jdbc.sql("""
                        insert into agent_plan_checkpoint
                            (id, plan_id, run_id, workspace_id, user_id, sequence, reason,
                             status, state_json, budget_json, created_at)
                        values (:id, :planId, :runId, :workspaceId, :userId, 1, 'SAFE_POINT',
                                'AVAILABLE', '{"evidence":["saved"]}'::jsonb,
                                '{"usedNodes":1,"usedToolAttempts":1,"usedModelTokens":50,
                                  "estimatedCostCny":0.001,"status":"ACTIVE"}'::jsonb, :now)
                        """).param("id", checkpointId).param("planId", planId).param("runId", runId)
                .param("workspaceId", WORKSPACE).param("userId", USER)
                .param("now", Timestamp.from(started.plusSeconds(2))).update();

        var repositories = new JdbcRepositoryAnalysisStore(jdbc);
        var requestId = UUID.randomUUID();
        byte[] uploaded = {1, 2, 3};
        String digest = "f".repeat(64);
        tx(() -> {
            assertThat(repositories.lockRequest(ACTOR, requestId)).isEmpty();
            repositories.save(ACTOR, runId, requestId, digest, new RepositoryAnalysisStore.Source("demo", uploaded));
            return null;
        });
        assertThat(tx(() -> repositories.lockRequest(ACTOR, requestId)))
                .contains(new RepositoryAnalysisStore.Receipt(runId, digest));
        assertThat(repositories.findSourceFromCheckpoint(ACTOR, checkpointId).orElseThrow().compressedFiles())
                .isEqualTo(uploaded);
        assertThat(repositories.findInSession(ACTOR, sessionId).orElseThrow().compressedFiles()).isEqualTo(uploaded);
        var otherUser = new ActorContext(UUID.randomUUID(), WORKSPACE);
        assertThat(repositories.findSource(otherUser, runId)).isEmpty();
        assertThat(repositories.findInSession(otherUser, sessionId)).isEmpty();
        assertThat(repositories.findSourceFromCheckpoint(otherUser, checkpointId)).isEmpty();

        Instant takeoverAt = started.plusSeconds(31);
        assertThat(store.queueSnapshot(takeoverAt))
                .isEqualTo(new DurableChatRunStore.QueueSnapshot(0, 1, 1, 0, 31));
        DurableChatRunStore.WorkLease second = tx(() -> store.claim(
                "server-b", 1, 3, Duration.ofSeconds(30), takeoverAt).getFirst());
        DurableChatRunStore.AttemptPreparation preparation = tx(() -> store.prepareAttempt(
                runId, second.leaseToken(), takeoverAt.plusSeconds(1)));

        assertThat(second.reclaimed()).isTrue();
        assertThat(second.attemptCount()).isEqualTo(2);
        assertThat(preparation.recovered()).isTrue();
        assertThat(second.reclaimDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(preparation.recoveryCheckpointId()).isEqualTo(checkpointId);
        assertThat(store.queueSnapshot(takeoverAt))
                .isEqualTo(new DurableChatRunStore.QueueSnapshot(0, 1, 0, 0, 0));
        assertThat(jdbc.sql("select status from agent_plan where id = :id")
                .param("id", planId).query(String.class).single()).isEqualTo("SUPERSEDED");
        assertThat(jdbc.sql("select status from agent_plan_node where id = :id")
                .param("id", nodeId).query(String.class).single()).isEqualTo("CANCELLED");
        assertThat(jdbc.sql("select status from tool_call where id = :id")
                .param("id", toolCallId).query(String.class).single()).isEqualTo("FAILED");
        assertThat(jdbc.sql("select status from agent_step where id = :id")
                .param("id", stepId).query(String.class).single()).isEqualTo("FAILED");

        assertThat(tx(() -> store.appendEvent(runId, first.leaseToken(),
                "delta", "{\"content\":\"stale\"}", takeoverAt.plusSeconds(2)))).isEmpty();
        assertThat(tx(() -> store.appendEvent(runId, second.leaseToken(),
                "run_recovered", "{\"checkpointId\":\"" + checkpointId + "\"}",
                takeoverAt.plusSeconds(2)))).contains(2L);

        assertThat(store.requestCancel(ACTOR, runId, takeoverAt.plusSeconds(3))).isTrue();
        assertThat(tx(() -> store.renewLease(runId, second.leaseToken(),
                Duration.ofSeconds(30), takeoverAt.plusSeconds(4))))
                .isEqualTo(DurableChatRunStore.LeaseControl.CANCEL_REQUESTED);
        assertThat(tx(() -> store.markTerminal(
                runId, second.leaseToken(), "CANCELLED", null,
                "cancelled", "{\"type\":\"cancelled\"}", takeoverAt.plusSeconds(4))))
                .isTrue();
        assertThat(tx(() -> store.markTerminal(
                runId, first.leaseToken(), "FAILED", "STALE",
                "error", "{\"type\":\"error\"}", takeoverAt.plusSeconds(4))))
                .isFalse();

        DurableChatRunStore.WorkView view = store.findOwned(ACTOR, runId).orElseThrow();
        assertThat(view.status()).isEqualTo("CANCELLED");
        assertThat(view.recoveryCheckpointId()).isEqualTo(checkpointId);
        List<DurableChatRunStore.StoredEvent> events = store.events(ACTOR, runId, 0, 20);
        assertThat(events).extracting(DurableChatRunStore.StoredEvent::eventType)
                .containsExactly("started", "run_recovered", "cancelled");
    }

    @Test
    void forceClaimsRunAfterTotalTimeoutAndFencesTheOldWorker() {
        JdbcClient jdbc = JdbcClient.create(dataSource);
        JdbcDurableChatRunStore store = new JdbcDurableChatRunStore(jdbc);
        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        Instant started = Instant.parse("2026-08-22T12:00:00Z");

        jdbc.sql("""
                        insert into conversation_session
                            (id, workspace_id, owner_user_id, title, status, created_at, updated_at)
                        values (:id, :workspaceId, :userId, 'P2.3 timeout gate',
                                'ACTIVE', :now, :now)
                        """).param("id", sessionId).param("workspaceId", WORKSPACE)
                .param("userId", USER).param("now", Timestamp.from(started)).update();
        jdbc.sql("""
                        insert into agent_run
                            (id, workspace_id, owner_user_id, session_id, trace_id, status,
                             question, started_at, created_at)
                        values (:id, :workspaceId, :userId, :sessionId, :traceId, 'RUNNING',
                                'timeout gate', :now, :now)
                        """).param("id", runId).param("workspaceId", WORKSPACE)
                .param("userId", USER).param("sessionId", sessionId)
                .param("traceId", "p23-timeout-" + runId)
                .param("now", Timestamp.from(started)).update();
        tx(() -> {
            store.enqueue(new DurableChatRunStore.WorkDraft(
                            runId, WORKSPACE, USER, sessionId, "p23-timeout-" + runId,
                            true, "SYSTEM_ADMIN", "question", "context", null, 3, started),
                    "{\"type\":\"started\"}");
            return null;
        });

        DurableChatRunStore.WorkLease first = tx(() -> store.claim(
                "server-a", 1, 3, Duration.ofSeconds(120), started).getFirst());
        var plans = new com.jundaodsj.insightops.infrastructure.persistence.JdbcAgentOrchestrationStore(jdbc);
        var plan = plans.startRun(runId, new com.jundaodsj.insightops.agent.application.AgentOrchestrationStore.RunLimits(
                8, 1, 8, 500, java.math.BigDecimal.ONE), started);
        DurableChatRunStore.WorkLease timedOut = tx(() -> store.claimTimedOut(
                "timeout-sweeper", 1, Duration.ofSeconds(90),
                Duration.ofSeconds(30), started.plusSeconds(91)).getFirst());

        assertThat(timedOut.runId()).isEqualTo(runId);
        assertThat(timedOut.reclaimed()).isTrue();
        assertThat(timedOut.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(tx(() -> store.appendEvent(runId, first.leaseToken(),
                "delta", "{\"content\":\"stale\"}", started.plusSeconds(92)))).isEmpty();
        assertThat(tx(() -> store.markTerminal(
                runId, timedOut.leaseToken(), "FAILED", "TIMED_OUT",
                "", "{\"type\":\"error\"}", started.plusSeconds(92)))).isTrue();
        assertThat(store.findOwned(ACTOR, runId).orElseThrow().status()).isEqualTo("FAILED");
        plans.updateBudget(runId, new com.jundaodsj.insightops.agent.application.AgentOrchestrationStore.BudgetSnapshot(
                1, 1, 30, java.math.BigDecimal.ZERO, "ACTIVE", null), started.plusSeconds(93));
        plans.finishPlan(plan.planId(), "FAILED", started.plusSeconds(93));
        assertThat(jdbc.sql("select status from agent_run_budget where run_id = :id")
                .param("id", runId).query(String.class).single()).isEqualTo("CLOSED");
        assertThat(jdbc.sql("select status from agent_plan where id = :id")
                .param("id", plan.planId()).query(String.class).single()).isEqualTo("SUPERSEDED");
    }

    private static <T> T tx(Supplier<T> action) {
        return transactions.execute(status -> action.get());
    }

    private static String environment(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
