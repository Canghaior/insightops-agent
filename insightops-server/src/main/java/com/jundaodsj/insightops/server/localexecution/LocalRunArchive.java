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

    /** Only these messages are safe to return to the caller. Never expose filesystem exceptions. */
    static final class IntegrityException extends IOException {
        private IntegrityException(String message) { super(message); }
    }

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
        if (!ordinary(file)) throw new IntegrityException("补丁原件缺失或路径无效，请恢复本轮原件后重试。");
        byte[] data;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            data = input.readNBytes(limit + 1);
        }
        if (data.length > limit) throw new IntegrityException("补丁原件超出允许大小，请核对本轮原件。");
        if (!LocalWorkspaces.sha(data).equals(sha)) {
            throw new IntegrityException("补丁原件与本轮登记的 SHA-256 不一致，请恢复正确原件后重试。");
        }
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
            byte[] source = verificationBytes(detail);
            if (source != null) {
                total += source.length;
                item(zip, "verification.json", source, manifest);
            }
            boolean hasPatch = false;
            for (Path path : files) {
                String name = "artifacts/" + base.relativize(path).toString().replace('\\', '/');
                byte[] bytes;
                if ("artifacts/changes.patch".equals(name)) {
                    if (detail.run().patchSha256() == null) throw new IntegrityException("累计补丁缺少运行登记摘要。");
                    // Write the checked snapshot itself. A second read could package different bytes.
                    bytes = patch(detail.run());
                    hasPatch = true;
                } else {
                    if (!ordinary(path) || Files.size(path) > MAX_TOTAL_BYTES - total) {
                        throw new IOException("运行原件超出交接包大小或路径范围。");
                    }
                    bytes = Files.readAllBytes(path);
                }
                if ((total += bytes.length) > MAX_TOTAL_BYTES) throw new IOException("运行原件超出交接包大小。");
                item(zip, name, bytes, manifest);
            }
            if (detail.run().patchSha256() != null && !hasPatch) {
                throw new IntegrityException("已登记的累计补丁 changes.patch 缺失，请恢复本轮原件后再导出。");
            }
            item(zip, "manifest.json", json.writerWithDefaultPrettyPrinter().writeValueAsBytes(
                    new Manifest("insightops.local-execution/v1", detail.run().id(), manifest)), null);
        }
        return stream.toByteArray();
    }

    private byte[] verificationBytes(LocalRunStore.Detail detail) throws IOException {
        var gate = detail.verification();
        String document = detail.verificationDocument();
        if (gate == null && document == null) return null;
        if (gate == null || document == null) throw new IntegrityException("任务验证登记或原件缺失。");
        byte[] bytes = document.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (!LocalWorkspaces.sha(bytes).equals(gate.evidenceSha256())) {
            throw new IntegrityException("任务验证原件的 SHA-256 不一致。");
        }
        var pin = new LocalVerification.Pin(gate.required(), gate.evidenceSha256(), document);
        if (!gate.equals(LocalVerification.inspect(detail.run(), pin, json))) {
            throw new IntegrityException("任务验证结论与本轮登记的原件不匹配。");
        }
        return bytes;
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
