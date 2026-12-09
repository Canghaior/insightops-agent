package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Run;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

final class LocalWorktreeApplication {
    static final String APPROVAL_FILENAME = "worktree-application-approval.json";
    private static final int MAX_FILE_BYTES = 64 * 1024;

    record Approval(UUID runId, String patchSha256, String repository, String branch, String worktree, String file) {}
    record Receipt(UUID runId, String patchSha256, String worktree, String file,
                   String beforeSha256, String afterSha256, boolean changed, Instant recordedAt) {}

    private final Path approvalFile;
    private final LocalBranchChanges branchChanges;
    private final LocalRunStore store;
    private final ObjectMapper json;

    LocalWorktreeApplication(Path data, LocalBranchChanges branchChanges, LocalRunStore store, ObjectMapper json) {
        this.approvalFile = data.resolve(APPROVAL_FILENAME);
        this.branchChanges = branchChanges;
        this.store = store;
        this.json = json;
    }

    synchronized Receipt apply(Run run, String patchSha256) throws IOException {
        if (!Files.isRegularFile(approvalFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本机未登记工作区应用授权。");
        }
        if (Files.size(approvalFile) > 8192) throw conflict("工作区应用授权无效。");
        var approval = json.readValue(Files.readAllBytes(approvalFile), Approval.class);
        if (approval == null || !run.id().equals(approval.runId()) || patchSha256 == null ||
                !patchSha256.matches("[0-9a-f]{64}") || !patchSha256.equals(approval.patchSha256()) ||
                !patchSha256.equals(run.patchSha256())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "工作区应用授权与试改补丁不匹配。");
        }
        var target = approvedFile(approval);
        var tested = branchChanges.testedFile(run, approval.repository(), approval.branch(), approval.file(), MAX_FILE_BYTES);
        if (Arrays.equals(tested.before(), tested.after())) throw conflict("补丁未改变授权文件的内容。");
        boolean changed = replaceChecked(target, tested.before(), tested.after());
        var receipt = new Receipt(run.id(), patchSha256, approval.worktree(), approval.file(),
                LocalWorkspaces.sha(tested.before()), LocalWorkspaces.sha(tested.after()), changed, Instant.now());
        if (changed) store.event(run.id(), "WORKTREE_PATCH_APPLIED", "本机工作区已应用通过测试的补丁。", receipt);
        return receipt;
    }

    private static Path approvedFile(Approval approval) throws IOException {
        if (approval.worktree() == null || approval.file() == null || approval.file().isBlank()) {
            throw conflict("工作区应用授权缺少目标文件。");
        }
        var root = Path.of(approval.worktree());
        var relative = Path.of(approval.file());
        if (!root.isAbsolute() || !root.equals(root.normalize()) || relative.getRoot() != null ||
                !relative.equals(relative.normalize()) || relative.startsWith("..") ||
                !approval.file().equals(relative.toString().replace('\\', '/')) ||
                !Files.isDirectory(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            throw conflict("请在本机授权中指定 Git 工作区和仓库内的单个文件。");
        }
        var target = root.resolve(relative);
        if (!target.startsWith(root)) throw conflict("目标文件在授权工作区之外。");
        return target;
    }

    private static boolean replaceChecked(Path target, byte[] before, byte[] after) throws IOException {
        byte[] current = currentBytes(target);
        if (Arrays.equals(current, after)) return false;
        if (!Arrays.equals(current, before)) throw conflict("工作区文件已变化，请重新核对补丁。");

        var staging = Files.createTempFile(target.getParent(), ".insightops-worktree-", ".tmp");
        try {
            Files.copy(target, staging, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            Files.write(staging, after);
            if (!Arrays.equals(currentBytes(target), before)) throw conflict("工作区文件已变化，请重新核对补丁。");
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (!Arrays.equals(currentBytes(target), after)) throw new IOException("工作区应用后的字节核对失败。");
            return true;
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private static byte[] currentBytes(Path target) throws IOException {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || !target.equals(target.toRealPath()) ||
                Files.size(target) > MAX_FILE_BYTES) {
            throw conflict("工作区目标须为授权路径中的常规文件。");
        }
        return Files.readAllBytes(target);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
