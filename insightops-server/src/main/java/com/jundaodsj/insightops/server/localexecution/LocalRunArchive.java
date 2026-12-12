package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class LocalRunArchive {
    private static final long MAX_TOTAL_BYTES = 56L * 1024 * 1024;
    private static final LocalDateTime ZIP_TIME = LocalDateTime.of(1980, 1, 1, 0, 0);

    private record Entry(String path, long size, String sha256) {}
    private record Manifest(String schema, UUID runId, List<Entry> files) {}
    private final Path root;
    private final ObjectMapper json;

    LocalRunArchive(Path data, ObjectMapper json) throws IOException {
        root = Files.createDirectories(data.resolve("runs"));
        this.json = json;
    }

    Path create(UUID id) throws IOException {
        var path = Files.createDirectory(root.resolve(id.toString()));
        Files.createDirectory(path.resolve("artifacts"));
        return path;
    }

    byte[] patch(LocalRunStore.Run run) throws IOException {
        if (run.patchSha256() == null) return new byte[0];
        return verifiedPatch(run.id(), "changes.patch", run.patchSha256(), LocalWorkspaces.MAX_PATCH);
    }

    byte[] testedPatch(LocalRunStore.Run run, LocalRunStore store) throws IOException {
        if (run.status() != LocalRunStore.Status.SUCCEEDED || run.verificationId() == null || run.patchSha256() == null ||
                !store.passedCandidate(run.id(), run.patchSha256())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先在试改中取得该累计补丁的通过结果。");
        }
        verifyGate(run, store, null);
        return patch(run);
    }

    void verifyGate(LocalRunStore.Run run, LocalRunStore store, String resultTree) {
        var gate = store.verification(run);
        if (gate == null) return;
        if (gate.status() != LocalVerification.State.PASSED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务验证未通过。" + gate.reason());
        }
        if (resultTree != null && !resultTree.equals(gate.resultTree())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标结果树与已验证的代码不一致。");
        }
    }

    byte[] roundPatch(UUID id, String sha) throws IOException {
        return verifiedPatch(id, "round.patch", sha, LocalWorkspaces.MAX_ROUND_PATCH);
    }

    private byte[] verifiedPatch(UUID id, String name, String sha, int limit) throws IOException {
        var file = artifacts(id).resolve(name);
        if (!ordinary(file) || Files.size(file) > limit) {
            throw new IOException("本次实际补丁原件当前不可用。");
        }
        byte[] data = Files.readAllBytes(file);
        if (!LocalWorkspaces.sha(data).equals(sha)) throw new IOException("本次补丁的 SHA-256 不一致。");
        return data;
    }

    Path workspace(UUID id) throws IOException {
        var workspace = root.resolve(id.toString()).resolve("workspace");
        var metadata = workspace.resolve(".git");
        if (!Files.isDirectory(metadata, LinkOption.NOFOLLOW_LINKS) || !metadata.toRealPath().equals(metadata)) {
            throw new IOException("上轮已保存的 Git 副本当前不可用。");
        }
        return workspace;
    }

    byte[] zip(LocalRunStore.Detail detail) throws IOException {
        var base = artifacts(detail.run().id());
        List<Path> files = List.of();
        if (Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
            try (var entries = Files.walk(base)) {
                files = entries.filter(LocalRunArchive::regular).sorted().toList();
            }
        }
        var stream = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(stream)) {
            List<Entry> manifest = new ArrayList<>();
            byte[] trace = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(detail);
            long total = trace.length;
            item(zip, "execution.json", trace, manifest);
            if (detail.verificationDocument() != null) {
                byte[] source = detail.verificationDocument().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (!LocalWorkspaces.sha(source).equals(detail.verification().evidenceSha256())) {
                    throw new IOException("任务验证原件的 SHA-256 不一致。");
                }
                total += source.length;
                item(zip, "verification.json", source, manifest);
            }
            for (Path path : files) {
                if (!ordinary(path) || (total += Files.size(path)) > MAX_TOTAL_BYTES) {
                    throw new IOException("运行原件超出交接包大小或路径范围。");
                }
                String name = "artifacts/" + base.relativize(path).toString().replace('\\', '/');
                item(zip, name, Files.readAllBytes(path), manifest);
            }
            item(zip, "manifest.json", json.writerWithDefaultPrettyPrinter().writeValueAsBytes(
                    new Manifest("insightops.local-execution/v1", detail.run().id(), manifest)), null);
        }
        return stream.toByteArray();
    }

    private Path artifacts(UUID id) { return root.resolve(id.toString()).resolve("artifacts"); }

    private static boolean regular(Path file) { return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS); }

    private static boolean ordinary(Path file) throws IOException { return regular(file) && file.toRealPath().equals(file); }

    private static void item(ZipOutputStream zip, String name, byte[] bytes, List<Entry> manifest) throws IOException {
        var entry = new ZipEntry(name);
        entry.setTimeLocal(ZIP_TIME);
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
        if (manifest != null) manifest.add(new Entry(name, bytes.length, LocalWorkspaces.sha(bytes)));
    }
}
