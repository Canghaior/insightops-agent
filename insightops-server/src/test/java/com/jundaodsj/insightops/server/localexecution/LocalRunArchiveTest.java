package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.jundaodsj.insightops.server.localexecution.LocalVerification.*;
import static com.jundaodsj.insightops.server.localexecution.LocalWorkspaces.sha;
import static org.assertj.core.api.Assertions.*;

class LocalRunArchiveTest {
    private static final byte[] PATCH = {1, 2, 3};
    private static final String REV = "b".repeat(40);
    private static final String HASH = "a".repeat(64);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final UUID id = UUID.randomUUID(), report = UUID.randomUUID(), task = UUID.randomUUID();
    private LocalRunArchive archive;
    private Path file;
    private LocalRunStore.Detail detail;

    @BeforeEach void setup(@TempDir Path root) throws Exception {
        archive = new LocalRunArchive(root.toRealPath(), json);
        file = archive.create(id).resolve("artifacts/changes.patch");
        Files.write(file, PATCH);
        var trial = new Trial("sample", "1", true, REV, sha(PATCH), "c".repeat(40), HASH,
                new Build(0, true, 1, 2, 0, 0, 0),
                new LocalVerification.Runtime(HASH, HASH, HASH, true, 200, Map.of("quantity", true), null));
        var spec = new Spec(report, task, Stage.BUSINESS, HASH, 1, 1, List.of(trial));
        var pin = new Pin(Stage.BUSINESS, sha(json.writeValueAsBytes(spec)), json.writeValueAsString(spec));
        var run = ordinary(sha(PATCH)).run();
        detail = new LocalRunStore.Detail(run, List.of(), inspect(run, pin, json), pin.document());
        assertThat(detail.verification().status()).isEqualTo(State.PASSED);
    }

    private LocalRunStore.Detail ordinary(String digest) {
        var command = new LocalRunStore.Command(id, "sample", REV, null, null, List.of(), null, null);
        var run = new LocalRunStore.Run(id, report, task, id, id, id, 1, HASH, null, command,
                LocalRunStore.Status.SUCCEEDED, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH, false, "", id, digest);
        return new LocalRunStore.Detail(run, List.of(), null, null);
    }

    private Map<String, byte[]> unpack(byte[] zip) throws Exception {
        var files = new HashMap<String, byte[]>();
        try (var input = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry; (entry = input.getNextEntry()) != null; ) {
                assertThat(files.put(entry.getName(), input.readAllBytes())).isNull();
            }
        }
        var manifest = json.readTree(files.remove("manifest.json"));
        assertThat(manifest.path("runId").asText()).isEqualTo(id.toString());
        var remaining = new HashMap<>(files);
        for (var entry : manifest.required("files")) {
            byte[] data = remaining.remove(entry.required("path").asText());
            assertThat(data).hasSize(entry.required("size").asInt());
            assertThat(sha(data)).isEqualTo(entry.required("sha256").asText());
        }
        assertThat(remaining).isEmpty();
        return files;
    }

    @Test void completeArchiveBindsActualBytesToRunTrialAndManifest() throws Exception {
        byte[] bytes = archive.zip(detail);
        var files = unpack(bytes);
        var trace = json.readTree(files.get("execution.json"));
        var patch = files.get("artifacts/changes.patch");
        assertThat(patch).isEqualTo(PATCH);
        assertThat(sha(patch)).isEqualTo(trace.at("/run/patchSha256").asText());
        byte[] document = files.get("verification.json");
        assertThat(sha(document)).isEqualTo(trace.at("/verification/evidenceSha256").asText());
        assertThat(json.readTree(document).at("/trials/0/patchSha256").asText()).isEqualTo(sha(patch));
        assertThat(archive.zip(detail)).isEqualTo(bytes);
    }

    @Test void nestedCopyCannotReplaceTheRequiredFile() throws Exception {
        Files.move(file, Files.createDirectory(file.resolveSibling("backup")).resolve("changes.patch"));
        rejected(detail, "缺失");
    }

    @Test void equalLengthCorruptionDoesNotRewriteHistory() throws Exception {
        byte[] before = archive.zip(detail);
        Files.write(file, new byte[]{1, 2, 2});
        rejected(detail, "SHA-256");
        assertThat(detail.verification().status()).isEqualTo(State.PASSED);
        Files.write(file, PATCH);
        assertThat(archive.zip(detail)).isEqualTo(before);
    }

    @Test void ordinaryTaskWithoutPolicyStillRequiresItsOwnDigest() throws Exception {
        assertThat(unpack(archive.zip(ordinary(sha(PATCH))))).containsOnlyKeys("execution.json", "artifacts/changes.patch");
        rejected(ordinary(HASH), "SHA-256");
        rejected(ordinary(null), "登记摘要");
        Files.delete(file);
        rejected(ordinary(sha(PATCH)), "缺失");
    }

    @Test void registeredEmptyPatchAndNoPatchAreDifferent() throws Exception {
        Files.write(file, new byte[0]);
        assertThat(unpack(archive.zip(ordinary(sha(new byte[0])))).get("artifacts/changes.patch")).isEmpty();
        Files.delete(file);
        assertThat(unpack(archive.zip(ordinary(null)))).containsOnlyKeys("execution.json");
    }

    @Test void sizeLimitIsIndependentOfDigest() throws Exception {
        byte[] bytes = new byte[LocalWorkspaces.MAX_PATCH + 1];
        Files.write(file, bytes);
        rejected(ordinary(sha(bytes)), "大小");
    }

    @Test void verificationMustBePresentIntactAndBoundToThisRun() throws Exception {
        var gate = detail.verification();
        var document = detail.verificationDocument();
        rejected(new LocalRunStore.Detail(detail.run(), List.of(), gate, null), "缺失");
        rejected(new LocalRunStore.Detail(detail.run(), List.of(), null, document), "缺失");
        rejected(new LocalRunStore.Detail(detail.run(), List.of(), gate, document + " "), "SHA-256");
        Files.write(file, new byte[]{7});
        var other = ordinary(sha(new byte[]{7})).run();
        rejected(new LocalRunStore.Detail(other, List.of(), gate, document), "不匹配");
    }

    private void rejected(LocalRunStore.Detail input, String reason) {
        assertThatThrownBy(() -> archive.zip(input)).isInstanceOf(LocalRunArchive.IntegrityException.class)
                .hasMessageContaining(reason);
    }
}
