package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Snapshot;
import com.jundaodsj.insightops.businesssystem.application.MavenPomFacts;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.infrastructure.config.ResearchModelCatalog;
import com.jundaodsj.insightops.infrastructure.model.DeepSeekCostEstimator;
import com.jundaodsj.insightops.model.application.AgentPlanningModelGateway;
import com.jundaodsj.insightops.model.application.ResearchModel;
import com.jundaodsj.insightops.report.application.BuildEvidence.Role;
import com.jundaodsj.insightops.report.application.EngineeringTaskStore.Readiness;
import com.jundaodsj.insightops.report.application.EngineeringTaskStore.TaskVersion;
import com.jundaodsj.insightops.server.businesssystem.EngineeringBaselineService;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Command;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Continuation;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.ContinueCommand;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Detail;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Run;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Status;
import com.jundaodsj.insightops.server.report.EngineeringTaskService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

final class LocalEngineeringRuns {
    private static final Logger LOG = LoggerFactory.getLogger(LocalEngineeringRuns.class);
    private static final int MAX_CANDIDATE_BUILDS = 3;
    private static final long DATABASE_WORKER_LOCK = 4326153907212011L;

    record ModelOption(String id, String label, String provider) {}
    private record RoundStart(String tree, byte[] inheritedPatch) {}
    record Overview(boolean enabled, boolean taskReady, List<LocalWorkspaces.Workspace> workspaces,
                    List<ModelOption> models, List<Run> runs) {
        static Overview disabled() { return new Overview(false, false, List.of(), List.of(), List.of()); }
    }

    private final LocalWorkspaces workspaces;
    private final LocalBuildRunner runner;
    private final LocalRunStore store;
    private final LocalRunArchive archive;
    private final LocalBranchChanges branchChanges;
    private final LocalWorktreeApplication worktreeApplication;
    private final LocalWorktreeChanges worktreeChanges;
    private final LocalBuildEvidence evidence;
    private final EngineeringTaskService tasks;
    private final EngineeringBaselineService baselines;
    private final ResearchModelCatalog catalog;
    private final AgentPlanningModelGateway gateway;
    private final DeepSeekCostEstimator estimator;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final DataSource dataSource;
    private final long modelTokenLimit;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("insightops-local-engineering").factory());
    private final Map<UUID, AtomicBoolean> cancellations = new ConcurrentHashMap<>();
    private Connection databaseLock;

    LocalEngineeringRuns(LocalExecutionProperties config, LocalRunStore store, LocalBuildEvidence evidence,
                         EngineeringTaskService tasks, EngineeringBaselineService baselines, ResearchModelCatalog catalog,
                         AgentPlanningModelGateway gateway, DeepSeekCostEstimator estimator, ObjectMapper json,
                         TransactionTemplate tx, DataSource dataSource) throws IOException {
        this.workspaces = new LocalWorkspaces(config);
        this.runner = new LocalBuildRunner(config, workspaces, json);
        this.archive = new LocalRunArchive(workspaces.data(), json);
        this.branchChanges = new LocalBranchChanges(workspaces, archive, store, json);
        this.worktreeApplication = new LocalWorktreeApplication(workspaces.data(), branchChanges, store, json);
        this.worktreeChanges = new LocalWorktreeChanges(workspaces, archive, store, json);
        this.store = store;
        this.evidence = evidence;
        this.tasks = tasks;
        this.baselines = baselines;
        this.catalog = catalog;
        this.gateway = gateway;
        this.estimator = estimator;
        this.json = json;
        this.tx = tx;
        this.dataSource = dataSource;
        this.modelTokenLimit = config.modelTokenLimit();
    }

    @PostConstruct
    void initialize() throws SQLException {
        databaseLock = dataSource.getConnection();
        try {
            if (!lock("pg_try_advisory_lock")) throw new IllegalStateException("该本地数据库已有工程执行实例。");
            for (UUID id : store.active()) {
                runner.recover(id);
                store.finish(id, Status.INTERRUPTED, "进程在完成前中断，已保留当时的可取得证据。", null, null, false);
            }
        } catch (RuntimeException | SQLException e) {
            release();
            throw e;
        }
    }

    @PreDestroy
    void close() {
        cancellations.values().forEach(c -> c.set(true));
        worker.shutdown();
        try {
            if (!worker.awaitTermination(6, TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException e) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
        release();
    }

    private boolean lock(String function) throws SQLException {
        try (var statement = databaseLock.prepareStatement("select " + function + "(?)")) {
            statement.setLong(1, DATABASE_WORKER_LOCK);
            try (var result = statement.executeQuery()) { return result.next() && result.getBoolean(1); }
        }
    }

    private void release() {
        if (databaseLock == null) return;
        try (var connection = databaseLock) { lock("pg_advisory_unlock"); }
        catch (SQLException e) { LOG.warn("Unable to release the local engineering worker lock", e); }
        finally { databaseLock = null; }
    }

    Overview overview(ActorContext actor, UUID report, UUID taskId) throws IOException {
        var task = tasks.version(actor, report, taskId);
        var options = catalog.available().stream().map(m -> new ModelOption(m.id(), m.label(), m.provider())).toList();
        var choices = workspaces.list(actor.workspaceId()).stream()
                .map(workspace -> new LocalWorkspaces.Workspace(workspace.id(), workspace.revision(), workspace.toolchains().stream()
                        .filter(toolchain -> toolchain == LocalToolchain.MAVEN
                                ? task.engineeringBaselineId() != null
                                : task.engineeringBaselineId() == null && runner.hasMultiLanguageImage())
                        .toList()))
                .filter(workspace -> !workspace.toolchains().isEmpty()).toList();
        return new Overview(true, ready(task), choices, options, store.list(actor, report, taskId));
    }

    Run start(ActorContext actor, UUID report, UUID taskId, Command raw) throws IOException {
        if (raw != null && raw.continuation() != null) {
            throw new IllegalArgumentException("请从已保存的本地运行继续试改。");
        }
        return enqueue(actor, report, taskId, validated(raw), null);
    }

    Run continueRun(ActorContext actor, UUID report, UUID taskId, UUID runId, ContinueCommand raw) throws IOException {
        if (raw == null || raw.requestId() == null) throw new IllegalArgumentException("续跑需要有效的请求标识。");
        Run parent = lookup(actor, report, taskId, runId);
        if (!parent.canContinue()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "本轮尚无可继续的已保存补丁。");
        }
        Command origin = parent.input();
        String instruction = raw.instruction() == null || raw.instruction().isBlank()
                ? origin.instruction() : raw.instruction();
        var continuation = new Continuation(parent.id(), parent.patchSha256(), origin.round() + 1);
        var input = new Command(raw.requestId(), origin.workspace(), origin.sourceRevision(), origin.modelChoice(),
                instruction, origin.writeScopes(), origin.buildPlan(), continuation);
        return enqueue(actor, report, taskId, validated(input), parent);
    }

    private Run enqueue(ActorContext actor, UUID report, UUID taskId, Command input, Run parent) throws IOException {
        var task = tasks.version(actor, report, taskId);
        if (!ready(task)) throw new IllegalArgumentException("只有已经就绪的任务版本可以本地试改。");
        var previous = store.request(actor, report, taskId, input.requestId());
        if (previous.isPresent()) return replay(previous.get(), input);

        var toolchain = input.effectivePlan().toolchain();
        boolean maven = toolchain == LocalToolchain.MAVEN;
        if (maven && task.engineeringBaselineId() == null) {
            throw new IllegalArgumentException("Maven 试改需要本任务绑定的冻结工程基线。");
        }
        if (!maven && task.engineeringBaselineId() != null) {
            throw new IllegalArgumentException("任务已绑定 Maven 工程基线，请使用该基线对应的工具链。");
        }
        ResearchModel model = catalog.resolve(input.modelChoice());
        LocalWorkspaces.Workspace selected = null;
        if (parent == null) {
            selected = workspaces.check(actor.workspaceId(), input.workspace(), LocalProcess.ACTIVE);
            if (!selected.revision().equals(input.sourceRevision())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "登记仓库提交已变化，请刷新后重新选择起点。");
            }
            if (!selected.toolchains().contains(toolchain)) {
                throw new IllegalArgumentException("登记仓库在此提交缺少所选工具链需要的根目录构建配置。");
            }
        } else {
            archive.patch(parent);
            archive.workspace(parent.id());
        }
        Snapshot baseline = maven ? baselines.detail(actor, task.systemId(), task.engineeringBaselineId()) : null;
        String pom = null;
        LocalToolchainSnapshot toolchainSnapshot = null;
        if (maven) {
            if (baseline.baseline().version() != task.engineeringBaselineVersion()) throw new IllegalArgumentException("冻结基线版本不匹配。");
            var original = baselines.download(actor, task.systemId(), task.engineeringBaselineId(), MavenPomFacts.PATH);
            pom = LocalWorkspaces.sha(original.bytes());
        } else {
            toolchainSnapshot = parent == null
                    ? workspaces.freeze(actor.workspaceId(), selected, toolchain, runner.freezeMultiLanguageImage(LocalProcess.ACTIVE), LocalProcess.ACTIVE)
                    : parent.toolchainSnapshot();
        }
        UUID id = UUID.randomUUID();
        if (!store.insert(id, actor, report, taskId, task.engineeringBaselineId(), task.engineeringBaselineVersion(),
                pom, toolchainSnapshot, input)) {
            return store.request(actor, report, taskId, input.requestId()).map(run -> replay(run, input)).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.CONFLICT, "已有一项本地工程任务在执行，请查看进度后重试。"));
        }
        var run = lookup(actor, report, taskId, id);
        var cancelled = new AtomicBoolean();
        cancellations.put(id, cancelled);
        try {
            worker.execute(() -> execute(actor, task, baseline, run, parent, model, cancelled));
        } catch (RuntimeException e) {
            cancellations.remove(id);
            store.finish(id, Status.INTERRUPTED, "当前进程未能启动本地执行。", null, null, false);
            throw e;
        }
        return run;
    }

    Detail detail(ActorContext actor, UUID report, UUID task, UUID run) {
        var found = lookup(actor, report, task, run);
        return new Detail(found, store.events(run));
    }

    Run cancel(ActorContext actor, UUID report, UUID task, UUID run) {
        var found = lookup(actor, report, task, run);
        if (!found.finished() && store.cancel(run)) {
            var cancelled = cancellations.get(run);
            if (cancelled != null) cancelled.set(true);
        }
        return lookup(actor, report, task, run);
    }

    byte[] evidence(ActorContext actor, UUID report, UUID task, UUID run) throws IOException {
        Detail detail = detail(actor, report, task, run);
        if (!detail.run().finished()) throw new ResponseStatusException(HttpStatus.CONFLICT, "请在本次运行收口后下载原件。");
        return archive.zip(detail);
    }

    byte[] patch(ActorContext actor, UUID report, UUID task, UUID run) throws IOException {
        return archive.patch(lookup(actor, report, task, run));
    }

    byte[] roundPatch(ActorContext actor, UUID report, UUID task, UUID runId) throws IOException {
        var detail = detail(actor, report, task, runId);
        var run = detail.run();
        if (run.input().continuation() == null) return archive.patch(run);
        if (run.patchSha256() == null) return new byte[0];
        String sha = detail.events().stream().filter(event -> event.type().equals("ROUND_CHANGES"))
                .map(event -> (String) event.details().get("sha256")).findFirst()
                .orElseThrow(() -> new IOException("本轮增量补丁当前不可用。"));
        return archive.roundPatch(runId, sha);
    }

    List<LocalWorkspaces.Branch> branches(ActorContext actor, UUID report, UUID task, UUID runId, String repository)
            throws IOException {
        return branchChanges.branches(lookup(actor, report, task, runId), repository);
    }

    List<LocalBranchChanges.Change> applications(ActorContext actor, UUID report, UUID task, UUID runId) {
        return branchChanges.history(lookup(actor, report, task, runId));
    }

    LocalBranchChanges.Preview previewApplication(ActorContext actor, UUID report, UUID task, UUID runId,
                                                   LocalBranchChanges.Selection selection) throws IOException {
        return branchChanges.preview(lookup(actor, report, task, runId), selection);
    }

    LocalBranchChanges.Change confirmApplication(ActorContext actor, UUID report, UUID task, UUID runId,
                                                   LocalBranchChanges.Command command) throws IOException {
        return branchChanges.confirm(lookup(actor, report, task, runId), command);
    }

    LocalWorktreeApplication.Receipt applyToWorktree(ActorContext actor, UUID report, UUID task, UUID runId,
                                                     String patchSha256) throws IOException {
        return worktreeApplication.apply(lookup(actor, report, task, runId), patchSha256);
    }

    LocalWorktreeChanges.Settings worktreeSettings(ActorContext actor, UUID report, UUID task, UUID runId,
                                                   boolean canSetTarget) throws IOException {
        return worktreeChanges.settings(lookup(actor, report, task, runId), canSetTarget);
    }

    LocalWorktreeChanges.Settings setWorktreeTarget(ActorContext actor, UUID report, UUID task, UUID runId,
                                                    LocalWorktreeChanges.TargetCommand target) throws IOException {
        return worktreeChanges.setTarget(lookup(actor, report, task, runId), target);
    }

    LocalWorktreeChanges.Preview previewWorktree(ActorContext actor, UUID report, UUID task, UUID runId) throws IOException {
        return worktreeChanges.preview(lookup(actor, report, task, runId));
    }

    LocalWorktreeChanges.Receipt confirmWorktree(ActorContext actor, UUID report, UUID task, UUID runId,
                                                  LocalWorktreeChanges.Command command) throws IOException {
        return worktreeChanges.confirm(lookup(actor, report, task, runId), command);
    }

    private Run lookup(ActorContext actor, UUID report, UUID task, UUID run) {
        tasks.version(actor, report, task);
        return store.find(actor, report, task, run).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到这次本地执行。"));
    }

    private static boolean ready(TaskVersion task) {
        return task.fields().readiness() == Readiness.READY;
    }

    private static Command validated(Command raw) {
        if (raw == null || raw.requestId() == null || raw.workspace() == null || raw.sourceRevision() == null ||
                !raw.sourceRevision().matches("[0-9a-f]{40}") || raw.modelChoice() == null || raw.modelChoice().isBlank() ||
                raw.instruction() == null || raw.instruction().isBlank() || raw.instruction().length() > 6000 ||
                raw.instruction().indexOf('\0') >= 0) {
            throw new IllegalArgumentException("请选择仓库、完整提交、模型并填写 1 至 6000 字符的本地改动指令。");
        }
        return new Command(raw.requestId(), raw.workspace(), raw.sourceRevision(), raw.modelChoice(),
                raw.instruction().strip(), LocalRepositoryFiles.writeScopes(raw.writeScopes(), raw.effectivePlan().toolchain()),
                LocalBuildPlan.ALL.equals(raw.effectivePlan()) ? null : raw.buildPlan(), raw.continuation());
    }

    private static Run replay(Run old, Command input) {
        if (!old.input().equals(input)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该提交标识已经用于其他本地任务输入。");
        }
        return old;
    }

    private void execute(ActorContext actor, TaskVersion task, Snapshot snapshot, Run run, Run parent, ResearchModel model,
                         AtomicBoolean cancelled) {
        UUID id = run.id();
        BooleanSupplier active = () -> !cancelled.get() && !Thread.currentThread().isInterrupted();
        try {
            if (lookup(actor, run.reportId(), run.taskVersionId(), id).cancelRequested()) cancelled.set(true);
            LocalCodingAgent.requireActive(active);
            perform(actor, task, snapshot, run, parent, model, active);
        } catch (LocalCodingAgent.Halt | IllegalArgumentException | IOException e) {
            stop(id, active, visibleError(e), e);
        } catch (RuntimeException e) {
            stop(id, active, "本地执行未能保存或完成。请查看运行记录。", e);
        } finally {
            cancellations.remove(id);
        }
    }

    private void perform(ActorContext actor, TaskVersion task, Snapshot snapshot, Run run, Run parent, ResearchModel model,
                         BooleanSupplier active) throws IOException {
        UUID id = run.id();
        var directory = archive.create(id);
        store.stage(id, Status.ANALYZING, "核对 Git 提交和冻结工程原件。");
        var input = run.input();
        var toolchain = input.effectivePlan().toolchain();
        var source = parent == null ? workspaces.registered(actor.workspaceId(), input.workspace()) : archive.workspace(parent.id());
        var root = snapshot == null
                ? workspaces.prepareToolchain(source, input.sourceRevision(), run.toolchainSnapshot(), directory, active)
                : workspaces.prepare(source, input.sourceRevision(), run.pomSha256(), directory, active);
        if (snapshot != null) verifyFrozenSources(snapshot, root);
        var files = new LocalRepositoryFiles(root, input.writeScopes(), toolchain);
        var workspaceFacts = new LinkedHashMap<String, Object>(Map.of("commit", input.sourceRevision(),
                "workspace", input.workspace(), "taskVersionId", run.taskVersionId(), "writeScopes", input.writeScopes(),
                "toolchain", toolchain));
        if (snapshot == null) workspaceFacts.put("toolchainSnapshot", run.toolchainSnapshot());
        else {
            workspaceFacts.put("pomSha256", run.pomSha256());
            workspaceFacts.put("baselineId", run.baselineId());
        }
        store.event(id, "WORKSPACE", "已建立独立工作副本并核对基线", workspaceFacts);
        store.stage(id, Status.BASELINE, "调用模型前，在隔离环境验证原始版本。工具链为 " + toolchain.label() + "。");
        var base = evidence.inspect(actor, run.reportId(), runBuild(run, "baseline", "", files, directory, active),
                Role.BASELINE, input.sourceRevision());
        store.event(id, "BUILD", "基线 " + toolchain.label() + " 结果", base.observation());
        LocalCodingAgent.requireActive(active);
        if (base.ran() == 0 || !base.issue().isEmpty() || base.build().execution().end() != LocalProcess.End.EXITED) {
            throw new LocalCodingAgent.Halt("基线未取得实际测试结果，尚未发起模型分析。" + base.issue());
        }

        byte[] inherited = parent == null ? new byte[0] : archive.patch(parent);
        var start = new RoundStart(workspaces.replay(root, inherited, active), inherited);
        if (parent != null) {
            store.event(id, "PATCH_RESTORED", "已在新副本恢复上轮补丁", run.input().continuation());
        }
        store.stage(id, Status.ANALYZING, parent == null ? "基线已实际执行，模型开始阅读项目。"
                : "冻结基线测试已执行，上轮补丁已恢复。模型开始阅读续跑起点。");
        var agent = new LocalCodingAgent(gateway, estimator, store, json, id, model, active, modelTokenLimit);
        String plan = agent.analyze(run, task, new LocalAgentTools(json, files, () -> { throw new IllegalStateException(); }, toolchain));
        store.event(id, "PLAN", "只读分析和试改计划", Map.of("text", plan));

        store.stage(id, Status.EDITING, "在独立副本试改，任何改动保留实际差异。");
        var candidates = new Candidates(actor, run, files, directory, base, start.tree(), active);
        String limitation = "";
        try {
            String answer = agent.edit(run, task, new LocalAgentTools(json, files, candidates::test, toolchain), plan, base);
            store.event(id, "SUMMARY", "模型提交的执行说明", Map.of("text", answer));
        } catch (LocalCodingAgent.Halt e) {
            LocalCodingAgent.requireActive(active);
            limitation = e.getMessage();
            store.event(id, "LIMIT", limitation, Map.of());
        }
        LocalCodingAgent.requireActive(active);
        byte[] patch = workspaces.diff(root, active);
        byte[] delta = parent == null ? patch : workspaces.stagedDiff(root, start.tree(), active);
        if (parent == null && delta.length == 0) {
            requireFinished(id, Status.FAILED, "本次运行没有形成可用的实际改动。" + limitation, null, null);
            return;
        }
        String sha = LocalWorkspaces.sha(patch);
        Files.write(directory.resolve("artifacts/changes.patch"), patch);
        if (parent != null) Files.write(directory.resolve("artifacts/round.patch"), delta);
        store.event(id, "ROUND_CHANGES", "已保存本轮文件改动", Map.of(
                "sha256", LocalWorkspaces.sha(delta), "cumulativeSha256", sha,
                "paths", workspaces.changedPaths(root, start.tree(), active)));
        if (delta.length == 0) {
            requireFinished(id, Status.FAILED, "本轮没有产生新改动，已保留续跑起点。" + limitation, null, sha);
            return;
        }
        if (!candidates.has(sha) && candidates.attempts < MAX_CANDIDATE_BUILDS) candidates.testPatch(patch, sha);
        if (!candidates.has(sha)) {
            requireFinished(id, Status.FAILED, "当前改动没有对应的已执行候选构建。" + limitation, null, sha);
            return;
        }
        var regression = verifyRegression(actor, run, files, directory, base, candidates.last, start, active);
        json.writeValue(directory.resolve("artifacts/regression-comparison.json").toFile(), regression);
        store.event(id, "REGRESSION", "原回归与新增用例对照", Map.of("comparison", regression));
        saveResult(actor, run, base, candidates.last, patch, sha, agent.observedModel(), limitation, regression, active);
    }

    private LocalRegressionComparison verifyRegression(ActorContext actor, Run run, LocalRepositoryFiles candidateFiles,
            Path directory, LocalBuildEvidence.Observed baseline, LocalBuildEvidence.Observed candidate,
            RoundStart start, BooleanSupplier active) throws IOException {
        if (run.input().effectivePlan().toolchain() != LocalToolchain.MAVEN) {
            return LocalRegressionComparison.compareJUnit(baseline, candidate);
        }
        var names = workspaces.newTestFiles(candidateFiles.root(), start.tree(), active);
        LocalBuildEvidence.Observed replay = null;
        String issue = "";
        if (names.stream().anyMatch(name -> name.startsWith("src/test/java/") && name.endsWith(".java"))) {
            try {
                store.stage(run.id(), Status.TESTING, "在原实现上验证候选新增的测试。");
                var probe = workspaces.withNewTests(candidateFiles.root(), run.input().sourceRevision(),
                        directory.resolve("regression-source"), start.inheritedPatch(), names, active);
                var testPatch = workspaces.diff(probe.root(), active);
                var build = runBuild(run, "baseline-with-new-tests", LocalWorkspaces.sha(testPatch), probe, directory, active);
                Files.write(build.artifacts().resolve("tests-only.patch"), workspaces.stagedDiff(probe.root(), start.tree(), active));
                replay = evidence.inspect(actor, run.reportId(), build, Role.BASELINE, run.input().sourceRevision());
                store.event(run.id(), "BUILD", run.input().continuation() == null
                        ? "原实现运行新增用例" : "续跑起点运行本轮新增用例", replay.observation());
                if (replay.build().execution().end() != LocalProcess.End.EXITED || replay.parsed() == null) {
                    issue = "原实现上的新增用例未取得完整测试观察。" + replay.issue();
                }
            } catch (IOException | IllegalArgumentException e) {
                issue = "新增用例的原实现对照未完成。" + visibleError(e);
            }
        } else {
            issue = "候选未新增 Java 测试源文件。";
        }
        LocalCodingAgent.requireActive(active);
        return LocalRegressionComparison.compare(baseline, replay, candidate, names, issue);
    }

    private void saveResult(ActorContext actor, Run run, LocalBuildEvidence.Observed baseline,
                            LocalBuildEvidence.Observed candidate, byte[] patch, String sha, String model,
                            String limitation, LocalRegressionComparison regression, BooleanSupplier active) {
        LocalCodingAgent.requireActive(active);
        boolean preserves = LocalBuildEvidence.preservesBaseline(baseline, candidate);
        boolean passed = candidate.passed() && preserves;
        String note = (passed ? "候选 " + run.input().effectivePlan().toolchain().label() + " 测试通过，基线测试仍实际执行。" :
                "候选未满足通过条件。" + (candidate.issue().isEmpty() ? "" : candidate.issue()) +
                        (!preserves && candidate.counts() != null ? "有基线测试在候选中缺失或未实际执行。" : "")) + limitation
                + " " + regression.summary();
        tx.executeWithoutResult(transaction -> {
            UUID verification = evidence.record(actor, run, baseline, candidate, patch, passed,
                    regression.failedThenPassed() > 0, note, model);
            requireFinished(run.id(), passed ? Status.SUCCEEDED : Status.FAILED, note, verification, sha);
        });
    }

    private LocalBuildRunner.Build runBuild(Run run, String label, String patchSha, LocalRepositoryFiles files,
                                            Path directory, BooleanSupplier active) throws IOException {
        return runner.run(run.id(), label, patchSha, files, directory, run.input().effectivePlan(), run.toolchainSnapshot(), active);
    }

    private void requireFinished(UUID run, Status status, String note, UUID verification, String sha) {
        if (!store.finish(run, status, note, verification, sha, true)) throw new LocalCodingAgent.Halt("执行已经取消或收口。");
    }

    private static void verifyFrozenSources(Snapshot baseline, Path root) throws IOException {
        for (var file : baseline.content().evidence().files()) {
            if (!file.path().startsWith("sources/") || file.path().equals(MavenPomFacts.PATH)) continue;
            var actual = root.resolve(file.path().substring("sources/".length())).normalize();
            if (!actual.startsWith(root) || !Files.isRegularFile(actual, LinkOption.NOFOLLOW_LINKS) ||
                    !actual.toRealPath().equals(actual) || Files.size(actual) != file.size() ||
                    !LocalWorkspaces.sha(Files.readAllBytes(actual)).equals(file.sha256())) {
                throw new LocalCodingAgent.Halt("冻结基线中的源码与选定提交不一致。" + file.path());
            }
        }
    }

    private void stop(UUID id, BooleanSupplier active, String reason, Exception failure) {
        boolean cancelled = !active.getAsBoolean();
        try {
            store.event(id, cancelled ? "CANCELLED" : "STOPPED", cancelled ? "已停止本地执行。" : reason,
                    Map.of("errorType", failure.getClass().getSimpleName()));
            if (!store.finish(id, cancelled ? Status.CANCELLED : Status.BLOCKED, cancelled ? "已取消。" : reason,
                    null, null, !cancelled)) {
                store.finish(id, Status.CANCELLED, "已取消。", null, null, false);
            }
        } catch (RuntimeException saveFailure) {
            LOG.warn("Unable to close local execution {}", id, saveFailure);
        }
        if (!cancelled && !(failure instanceof LocalCodingAgent.Halt)) {
            LOG.warn("Local execution {} stopped ({})", id, failure.getClass().getSimpleName());
        }
    }

    private static String visibleError(Exception error) {
        String note = error.getMessage();
        return note == null || note.isBlank() ? "本地执行受阻。" : note.substring(0, Math.min(900, note.length()));
    }

    private final class Candidates {
        private final ActorContext actor;
        private final Run run;
        private final LocalRepositoryFiles files;
        private final Path directory;
        private final LocalBuildEvidence.Observed baseline;
        private final String startTree;
        private final BooleanSupplier active;
        private int attempts;
        private LocalBuildEvidence.Observed last;

        private Candidates(ActorContext actor, Run run, LocalRepositoryFiles files, Path directory,
                           LocalBuildEvidence.Observed baseline, String startTree, BooleanSupplier active) {
            this.actor = actor;
            this.run = run;
            this.files = files;
            this.directory = directory;
            this.baseline = baseline;
            this.startTree = startTree;
            this.active = active;
        }

        private boolean has(String sha) { return last != null && sha.equals(last.build().patchSha256()); }

        private Map<String, Object> test() throws IOException {
            byte[] patch = workspaces.diff(files.root(), active);
            byte[] delta = run.input().continuation() == null ? patch : workspaces.stagedDiff(files.root(), startTree, active);
            if (delta.length == 0) throw new IllegalArgumentException("本轮尚无实际文件变更，先完成试改。");
            String sha = LocalWorkspaces.sha(patch);
            if (!has(sha)) testPatch(patch, sha);
            var facts = last.observation();
            facts.put("preservesBaselineTests", LocalBuildEvidence.preservesBaseline(baseline, last));
            return facts;
        }

        private void testPatch(byte[] patch, String sha) throws IOException {
            LocalCodingAgent.requireActive(active);
            if (attempts == MAX_CANDIDATE_BUILDS) throw new IllegalArgumentException("候选构建次数已用完。");
            String label = "candidate-" + ++attempts;
            var toolchain = run.input().effectivePlan().toolchain();
            store.stage(run.id(), Status.TESTING, "在隔离环境运行候选 " + toolchain.label() + " 测试，尝试 " + attempts + "。");
            var build = runBuild(run, label, sha, files, directory, active);
            Files.write(build.artifacts().resolve("change.patch"), patch);
            last = evidence.inspect(actor, run.reportId(), build, Role.CANDIDATE, run.input().sourceRevision());
            store.event(run.id(), "BUILD", "候选 " + toolchain.label() + " 结果 · 尝试 " + attempts, last.observation());
            LocalCodingAgent.requireActive(active);
            store.stage(run.id(), Status.EDITING, "已取得候选结果，整理变更及验证证据。");
        }
    }
}
