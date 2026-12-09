package com.jundaodsj.insightops.server.localexecution;

import com.jundaodsj.insightops.server.localexecution.LocalWorkspaces.TextChange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

final class LocalWorktreeFiles {
    private static final Logger LOG = LoggerFactory.getLogger(LocalWorktreeFiles.class);

    record Edit(String path, byte[] current, byte[] result, boolean added) {
        boolean pending() { return !Arrays.equals(current, result); }
    }

    private final Path root;

    LocalWorktreeFiles(Path root) { this.root = root; }

    List<Edit> inspect(List<TextChange> changes) throws IOException {
        var targets = new HashSet<Path>();
        var edits = new ArrayList<Edit>();
        for (var change : changes) {
            if (!targets.add(root.resolve(change.path()))) throw conflict(change.path());
            byte[] current = read(change.path());
            byte[] result = result(change, current);
            var edit = new Edit(change.path(), current, result, change.before() == null);
            if (edit.pending() && current != null && !Files.isWritable(root.resolve(change.path()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "原目录中的 " + change.path() + " 当前不可写。");
            }
            edits.add(edit);
        }
        return List.copyOf(edits);
    }

    private static byte[] result(TextChange change, byte[] current) {
        if (Arrays.equals(current, change.after()) || Arrays.equals(current, change.before())) return change.after();
        if (current != null && change.before() != null) {
            byte[] aligned = withLineEndingsOf(change.after(), current);
            if (Arrays.equals(current, aligned) || Arrays.equals(current, withLineEndingsOf(change.before(), current))) {
                return aligned;
            }
        }
        throw conflict(change.path());
    }

    private static byte[] withLineEndingsOf(byte[] content, byte[] reference) {
        String basis = new String(reference, StandardCharsets.UTF_8);
        String original = new String(content, StandardCharsets.UTF_8);
        String normalized = original.replace("\r\n", "\n");
        String bare = basis.replace("\r\n", "");
        boolean crlf = basis.contains("\r\n");
        if (bare.contains("\r") || crlf && bare.contains("\n") || normalized.contains("\r") ||
                !Arrays.equals(original.getBytes(StandardCharsets.UTF_8), content)) return content;
        return (crlf ? normalized.replace("\n", "\r\n") : normalized).getBytes(StandardCharsets.UTF_8);
    }

    void apply(List<Edit> edits) throws IOException {
        var written = new ArrayList<Edit>();
        var directories = new ArrayList<Path>();
        try {
            for (var edit : edits) {
                if (!edit.pending()) continue;
                resolve(edit.path(), directories);
                replace(edit.path(), edit.current(), edit.result());
                written.add(edit);
            }
            for (var edit : edits) {
                if (!Arrays.equals(read(edit.path()), edit.result())) throw conflict(edit.path());
            }
        } catch (IOException | ResponseStatusException failure) {
            boolean recovered = true;
            for (var edit : written.reversed()) {
                try {
                    replace(edit.path(), edit.result(), edit.current());
                } catch (IOException | ResponseStatusException recovery) {
                    failure.addSuppressed(recovery);
                    recovered = false;
                }
            }
            for (var directory : directories.reversed()) {
                try {
                    if (directory.toRealPath().equals(directory)) Files.delete(directory);
                } catch (IOException ignored) {
                    // A directory with another writer's files should remain in place.
                }
            }
            if (!recovered) {
                LOG.warn("Unable to restore every file after a local worktree application", failure);
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "写入中断，部分文件已有新的变动，无法自动恢复。请核对原目录的 Git 差异。");
            }
            throw failure;
        }
    }

    private void replace(String path, byte[] expected, byte[] bytes) throws IOException {
        Path file = resolve(path, null);
        if (!Arrays.equals(read(path), expected)) throw conflict(path);
        if (bytes == null) {
            Files.delete(file);
            return;
        }
        var staging = Files.createTempFile(file.getParent(), ".insightops-worktree-", ".tmp");
        try {
            if (expected != null) {
                Files.copy(file, staging, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            }
            Files.write(staging, bytes);
            if (!Arrays.equals(read(path), expected)) throw conflict(path);
            if (expected == null) Files.move(staging, file);
            else Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private byte[] read(String path) throws IOException {
        var file = resolve(path, null);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().equals(file) ||
                Files.size(file) > 2L * LocalRepositoryFiles.MAX_EDIT_BYTES) throw conflict(path);
        return Files.readAllBytes(file);
    }

    private Path resolve(String path, List<Path> create) throws IOException {
        var parent = root;
        var relative = Path.of(path);
        if (!root.toRealPath().equals(root)) throw conflict(path);
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            parent = parent.resolve(relative.getName(i));
            if (Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
                if (create != null) {
                    Files.createDirectory(parent);
                    create.add(parent);
                }
            } else if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || !parent.toRealPath().equals(parent) ||
                    !Files.notExists(parent.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                throw conflict(path);
            }
        }
        return parent.resolve(relative.getFileName());
    }

    private static ResponseStatusException conflict(String path) {
        return new ResponseStatusException(HttpStatus.CONFLICT,
                "原目录中的 " + path + " 当前版本与试改补丁冲突。请核对该文件，或用最新源码重新试改。");
    }
}
