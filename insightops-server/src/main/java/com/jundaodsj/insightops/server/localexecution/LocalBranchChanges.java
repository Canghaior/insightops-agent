package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Run;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Status;
import com.jundaodsj.insightops.server.localexecution.LocalWorkspaces.Branch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

final class LocalBranchChanges {
    private static final Logger LOG = LoggerFactory.getLogger(LocalBranchChanges.class);

    enum State { PENDING, COMMITTED, REJECTED }

    record Selection(String repository, String branch, UUID rollbackOf) {}
    record Plan(String repository, String branch, String revision, String resultTree, String patchSha256, UUID rollbackOf) {
        Selection selection() { return new Selection(repository, branch, rollbackOf); }
    }
    record Preview(Plan plan, boolean testedTree, List<String> paths, String diff) {}
    record Command(UUID requestId, Plan plan) {}
    record Change(UUID id, Plan plan, String commit, State state, String message, Instant recordedAt) {}
    record TestedFile(byte[] before, byte[] after) {}

    private final LocalWorkspaces workspaces;
    private final LocalRunArchive archive;
    private final LocalRunStore store;
    private final ObjectMapper json;

    LocalBranchChanges(LocalWorkspaces workspaces, LocalRunArchive archive, LocalRunStore store, ObjectMapper json) {
        this.workspaces = workspaces;
        this.archive = archive;
        this.store = store;
        this.json = json;
    }

    List<Branch> branches(Run run, String repository) throws IOException {
        return workspaces.branches(workspaces.registered(run.workspaceId(), repository));
    }

    synchronized List<Change> history(Run run) {
        var records = new LinkedHashMap<UUID, Change>();
        for (var event : store.branchEvents(run.id())) {
            var change = json.convertValue(event.details(), Change.class);
            records.put(change.id(), change);
        }
        return records.values().stream().map(change -> change.state() == State.PENDING
                ? recover(run, change, "目标分支未包含本次提交，请重新预览后重试。") : change).toList();
    }

    Preview preview(Run run, Selection selection) throws IOException {
        try (var scratch = new Scratch()) {
            return prepare(run, selection, null, scratch).preview();
        }
    }

    TestedFile testedFile(Run run, String repository, String branch, String file, int maxBytes) throws IOException {
        try (var scratch = new Scratch()) {
            var prepared = prepare(run, new Selection(repository, branch, null), run.input().sourceRevision(), scratch);
            if (!prepared.preview().testedTree() || !prepared.preview().paths().equals(List.of(file))) {
                throw conflict("补丁须来自已通过测试的起点，且只修改已授权文件。");
            }
            var result = prepared.root().resolve(file);
            if (!Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS) || Files.size(result) > maxBytes) {
                throw conflict("工作区应用需要一个符合大小限制的常规文件。");
            }
            return new TestedFile(workspaces.headFile(prepared.root(), file, maxBytes), Files.readAllBytes(result));
        }
    }

    synchronized Change confirm(Run run, Command command) throws IOException {
        if (command == null || command.requestId() == null || command.plan() == null) {
            throw new IllegalArgumentException("请先预览，再确认 Git 分支和补丁。");
        }
        var prior = history(run).stream().filter(item -> item.id().equals(command.requestId())).findFirst();
        if (prior.isPresent()) {
            if (!prior.get().plan().equals(command.plan())) throw conflict("同一个确认请求只能用于同一次预览。");
            return prior.get();
        }

        var plan = command.plan();
        try (var scratch = new Scratch()) {
            var prepared = prepare(run, plan.selection(), plan.revision(), scratch);
            if (!prepared.preview().plan().equals(plan)) {
                throw conflict("补丁或目标分支已变更，请重新预览。");
            }
            String prefix = plan.rollbackOf() == null ? "Apply" : "Revert";
            String commit = workspaces.commit(prepared.root(), plan.resultTree(), plan.revision(),
                    prefix + " InsightOps trial " + run.id() + "\n\nInsightOps-Operation: " + command.requestId()
                            + (plan.rollbackOf() == null ? "" : "\nInsightOps-Rollback-Of: " + plan.rollbackOf()));
            var pending = new Change(command.requestId(), plan, commit, State.PENDING, "正在更新本机分支。", Instant.now());
            store.event(run.id(), "GIT_CHANGE_PLANNED", "已确认目标分支和补丁", pending);
            try {
                workspaces.advance(prepared.root(), prepared.repository(), prepared.branch(), commit);
            } catch (IOException e) {
                return recover(run, pending, "Git 拒绝了分支更新。请核对分支提交和检出状态，再重新预览。");
            }
            return finish(run, pending, State.COMMITTED, plan.rollbackOf() == null ? "补丁已应用。" : "撤销提交已保存。");
        }
    }

    private Prepared prepare(Run run, Selection selection, String expected, Scratch scratch) throws IOException {
        if (selection == null || selection.branch() == null || selection.branch().isBlank()) {
            throw new IllegalArgumentException("请选择本机仓库和 Git 分支。");
        }
        var target = workspaces.registered(run.workspaceId(), selection.repository());
        var branch = find(workspaces.branches(target), selection.branch());
        if (expected != null && !branch.revision().equals(expected)) {
            throw conflict("目标分支的提交已变更，请重新预览。");
        }
        if (branch.checkedOut()) throw conflict("此分支正被工作区检出，请选择未检出的本机分支。");

        boolean reverse = selection.rollbackOf() != null;
        byte[] bytes;
        boolean testedTree = false;
        if (reverse) {
            var applied = rollbackSource(run, selection);
            if (!workspaces.containsCommit(target, branch.revision(), applied.commit())) {
                throw conflict("当前分支的历史已找不到原应用提交。");
            }
            bytes = workspaces.commitDiff(target, applied.plan().revision(), applied.commit());
        } else {
            if (run.status() != Status.SUCCEEDED || run.verificationId() == null || run.patchSha256() == null ||
                    !store.passedCandidate(run.id(), run.patchSha256())) {
                throw conflict("请先在试改中取得该累计补丁的通过结果。");
            }
            bytes = archive.patch(run);
            String original;
            try {
                original = workspaces.tree(target, run.input().sourceRevision());
            } catch (IOException e) {
                throw conflict("此仓库缺少试改所用的 Git 起点，请选择来自同一仓库的分支。");
            }
            testedTree = original.equals(workspaces.tree(target, branch.revision()));
        }
        if (bytes.length == 0) throw conflict("当前没有可提交的文件改动。");

        var root = workspaces.checkout(target, branch.revision(), scratch.directory.resolve("repo"), LocalProcess.ACTIVE);
        String tree;
        try {
            tree = workspaces.applyPatch(root, bytes, reverse, LocalProcess.ACTIVE);
        } catch (IOException e) {
            throw conflict(reverse ? "撤销与分支上的现有改动冲突，请先查看相关文件。" :
                    "累计补丁与目标分支上的改动冲突，请选择兼容的提交后重新预览。");
        }
        var paths = workspaces.changedPaths(root, "HEAD", LocalProcess.ACTIVE);
        if (paths.isEmpty()) throw conflict("目标分支没有产生可提交的文件改动。");
        var plan = new Plan(selection.repository(), branch.name(), branch.revision(), tree, run.patchSha256(), selection.rollbackOf());
        var diff = new String(workspaces.stagedDiff(root, "HEAD", LocalProcess.ACTIVE), StandardCharsets.UTF_8);
        return new Prepared(root, target, branch, new Preview(plan, testedTree, paths, diff));
    }

    private Change rollbackSource(Run run, Selection selection) {
        var changes = history(run);
        var applied = changes.stream().filter(item -> item.id().equals(selection.rollbackOf()) &&
                        item.state() == State.COMMITTED && item.plan().rollbackOf() == null)
                .findFirst().orElseThrow(() -> conflict("找不到此运行的已应用提交。"));
        if (!applied.plan().repository().equals(selection.repository()) || !applied.plan().branch().equals(selection.branch())) {
            throw conflict("请在原应用分支回滚此提交。");
        }
        if (changes.stream().anyMatch(item -> selection.rollbackOf().equals(item.plan().rollbackOf()) &&
                item.state() != State.REJECTED)) {
            throw conflict("此应用已回滚，或已有一项回滚在确认中。");
        }
        return applied;
    }

    private Change recover(Run run, Change change, String rejected) {
        boolean present;
        try {
            var repository = workspaces.registered(run.workspaceId(), change.plan().repository());
            var branch = find(workspaces.branches(repository), change.plan().branch());
            present = workspaces.containsCommit(repository, branch.revision(), change.commit());
        } catch (IOException | IllegalArgumentException | ResponseStatusException e) {
            return change; // Preserve the pending receipt until its Git history can be read.
        }
        return finish(run, change, present ? State.COMMITTED : State.REJECTED, present ? "已在分支历史确认提交。" : rejected);
    }

    private Change finish(Run run, Change change, State state, String message) {
        var result = new Change(change.id(), change.plan(), change.commit(), state, message, Instant.now());
        store.event(run.id(), "GIT_CHANGE_FINISHED", message, result);
        return result;
    }

    private static Branch find(List<Branch> branches, String name) {
        return branches.stream().filter(item -> item.name().equals(name)).findFirst()
                .orElseThrow(() -> conflict("目标本机分支不存在。"));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private record Prepared(Path root, Path repository, Branch branch, Preview preview) {}

    private final class Scratch implements AutoCloseable {
        private final Path directory;

        private Scratch() throws IOException {
            directory = Files.createTempDirectory(workspaces.data(), "branch-change-");
        }

        @Override
        public void close() {
            try {
                if (!directory.toRealPath().equals(directory) || !directory.getParent().equals(workspaces.data())) return;
                try (var paths = Files.walk(directory)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                }
            } catch (IOException e) {
                LOG.warn("Unable to remove temporary Git branch preview {}", directory.getFileName());
            }
        }
    }
}
