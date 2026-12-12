package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Run;
import com.jundaodsj.insightops.server.localexecution.LocalWorktreeFiles.Edit;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class LocalWorktreeChanges {
    static final String PREVIEW = "WORKTREE_PATCH_PREVIEWED";
    static final String STARTED = "WORKTREE_WRITE_STARTED";
    static final String FINISHED = "WORKTREE_WRITE_FINISHED";

    record Target(UUID id, String directory) {}
    record Settings(Target target, boolean canSetTarget, Receipt lastApplication) {}
    record TargetCommand(String directory) {}
    record FileState(String path, String before, String after) {
        boolean pending() { return !Objects.equals(before, after); }
    }
    record Plan(UUID previewId, UUID targetId, String patchSha256, List<FileState> files) {}
    record PathPreview(String path, boolean added, boolean pending) {}
    record Preview(UUID previewId, String directory, List<PathPreview> files, String diff) {}
    record Command(UUID previewId) {}
    record Receipt(UUID previewId, String directory, List<String> changedPaths, Instant recordedAt) {}

    private final LocalWorkspaces workspaces;
    private final LocalRunArchive archive;
    private final LocalRunStore store;
    private final ObjectMapper json;

    LocalWorktreeChanges(LocalWorkspaces workspaces, LocalRunArchive archive, LocalRunStore store, ObjectMapper json) {
        this.workspaces = workspaces;
        this.archive = archive;
        this.store = store;
        this.json = json;
    }

    synchronized Settings settings(Run run, boolean canSetTarget) throws IOException {
        return new Settings(target(run), canSetTarget, store.worktreeRecord(run.id(), FINISHED, null, Receipt.class).orElse(null));
    }

    synchronized Settings setTarget(Run run, TargetCommand command) throws IOException {
        if (command == null) throw new IllegalArgumentException("请选择要关联的原项目目录。");
        var file = targetFile(run);
        if (command.directory() == null) {
            Files.deleteIfExists(file);
        } else {
            var directory = workspaces.originalDirectory(command.directory());
            var current = target(run);
            if (current == null || !directory.toString().equals(current.directory())) {
                saveTarget(file, new Target(UUID.randomUUID(), directory.toString()));
            }
        }
        return settings(run, true);
    }

    synchronized Preview preview(Run run) throws IOException {
        var target = requireTarget(run);
        var files = new LocalWorktreeFiles(workspaces.originalDirectory(target.directory()));
        var prepared = prepare(run, files);
        var id = UUID.randomUUID();
        store.event(run.id(), PREVIEW, "已核对原目录和通过测试的补丁。",
                new Plan(id, target.id(), run.patchSha256(), states(prepared.edits())));
        return new Preview(id, target.directory(), prepared.edits().stream()
                .map(edit -> new PathPreview(edit.path(), edit.added(), edit.pending())).toList(), prepared.diff());
    }

    synchronized Receipt confirm(Run run, Command command) throws IOException {
        if (command == null || command.previewId() == null) {
            throw new IllegalArgumentException("请先预览原目录改动。");
        }
        var id = command.previewId();
        var prior = store.worktreeRecord(run.id(), FINISHED, id, Receipt.class);
        if (prior.isPresent()) return prior.get();
        var plan = store.worktreeRecord(run.id(), PREVIEW, id, Plan.class)
                .orElseThrow(() -> conflict("找不到该次预览，请重新预览。"));
        var target = requireTarget(run);
        if (!target.id().equals(plan.targetId()) || !Objects.equals(run.patchSha256(), plan.patchSha256())) {
            throw conflict("原目录关联或试改补丁已变化，请重新预览。");
        }
        var files = new LocalWorktreeFiles(workspaces.originalDirectory(target.directory()));
        var prepared = prepare(run, files);
        var actual = states(prepared.edits());
        boolean started = store.worktreeRecord(run.id(), STARTED, id, Command.class).isPresent();
        if (!matches(plan.files(), actual, started)) throw conflict("预览后的目标文件有变动，请重新预览。");
        if (!started) store.event(run.id(), STARTED, "已确认写入原项目目录。", command);
        try {
            files.apply(prepared.edits());
        } catch (IOException e) {
            throw conflict("原目录暂时无法写入。请检查文件是否被占用或设为只读，再重新预览。");
        }
        var receipt = new Receipt(id, target.directory(), plan.files().stream()
                .filter(FileState::pending).map(FileState::path).toList(), Instant.now());
        store.event(run.id(), FINISHED, receipt.changedPaths().isEmpty() ?
                "原目录已包含试改补丁。" : "已将通过测试的补丁写入原项目目录。", receipt);
        return receipt;
    }

    private Prepared prepare(Run run, LocalWorktreeFiles files) throws IOException {
        byte[] patch = archive.testedPatch(run, store);
        try (var scratch = workspaces.scratch()) {
            var baseline = workspaces.checkout(archive.workspace(run.id()), run.input().sourceRevision(),
                    scratch.directory().resolve("repo"), LocalProcess.ACTIVE);
            String result = workspaces.applyPatch(baseline, patch, false, LocalProcess.ACTIVE);
            archive.verifyGate(run, store, result);
            var changes = workspaces.stagedTextChanges(baseline);
            if (changes.isEmpty()) throw conflict("本次试改没有可写入的文件改动。");
            return new Prepared(files.inspect(changes), new String(patch, StandardCharsets.UTF_8));
        }
    }

    private static List<FileState> states(List<Edit> edits) {
        return edits.stream().map(edit -> new FileState(edit.path(),
                edit.current() == null ? null : LocalWorkspaces.sha(edit.current()), LocalWorkspaces.sha(edit.result()))).toList();
    }

    private static boolean matches(List<FileState> expected, List<FileState> actual, boolean started) {
        if (expected.size() != actual.size()) return false;
        for (int i = 0; i < expected.size(); i++) {
            var saved = expected.get(i);
            var current = actual.get(i);
            if (!saved.equals(current) && !(started && saved.path().equals(current.path()) &&
                    saved.after().equals(current.after()) && !current.pending())) return false;
        }
        return true;
    }

    private Target requireTarget(Run run) throws IOException {
        var target = target(run);
        if (target == null) throw conflict("请先关联原项目目录。");
        return target;
    }

    private Target target(Run run) throws IOException {
        var file = targetFile(run);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().equals(file) ||
                Files.size(file) > 8192) throw new IOException("原项目目录关联记录无效。");
        return json.readValue(Files.readAllBytes(file), Target.class);
    }

    private Path targetFile(Run run) throws IOException {
        String workspace = run.input().workspace();
        if (!LocalWorkspaces.validWorkspaceId(workspace)) throw new IllegalArgumentException("登记仓库标识无效。");
        var base = workspaces.data().resolve("original-worktrees");
        var directory = base.resolve(run.workspaceId().toString());
        for (var parent : List.of(base, directory)) {
            if (!Files.notExists(parent, LinkOption.NOFOLLOW_LINKS) &&
                    (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || !parent.toRealPath().equals(parent))) {
                throw new IOException("原项目目录关联记录路径无效。");
            }
        }
        return directory.resolve(workspace + ".json");
    }

    private void saveTarget(Path file, Target target) throws IOException {
        var directory = Files.createDirectories(file.getParent());
        if (!directory.toRealPath().equals(directory)) throw new IOException("原项目目录关联记录路径无效。");
        var temp = Files.createTempFile(directory, "target-", ".pending");
        try {
            Files.write(temp, json.writeValueAsBytes(target));
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private record Prepared(List<Edit> edits, String diff) {}
}
