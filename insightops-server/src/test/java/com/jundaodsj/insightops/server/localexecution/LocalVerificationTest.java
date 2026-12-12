package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.jundaodsj.insightops.server.localexecution.LocalVerification.*;
import static com.jundaodsj.insightops.server.localexecution.LocalVerification.State.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalVerificationTest {
    private static final String HASH = "a".repeat(64);
    private static final Build PASS = new Build(0, true, 1, 4, 0, 0, 0);
    private final ObjectMapper json = new ObjectMapper();
    private final LocalRunStore.Run run = mock(LocalRunStore.Run.class);

    private Trial row(String id, Build build, LocalVerification.Runtime rt) {
        return new Trial("trial", id, true, "b".repeat(40), HASH, "c".repeat(40), HASH, build, rt);
    }

    @Test void missingEmptyAndSkippedAreSeparate() {
        var samples = Map.of("未取得测试 XML", new Build(0, true, 0, null, null, null, null),
                "零用例", new Build(0, true, 1, 0, 0, 0, 0),
                "全部跳过", new Build(0, true, 1, 0, 0, 0, 3));
        samples.forEach((reason, build) -> {
            var result = evaluate(row("1", build, null), Stage.TESTS, 0);
            assertThat(result.tests()).isEqualTo(BLOCKED);
            assertThat(result.reason()).isEqualTo(reason);
        });
        assertThat(evaluate(row("1", null, null), Stage.TESTS, 0).status()).isEqualTo(NOT_RUN);
        assertThat(evaluate(row("1", new Build(1, false, 0, null, null, null, null), null),
                Stage.TESTS, 0).status()).isEqualTo(FAILED);
    }

    @Test void successAtALowerLayerCannotOverrideMissingOrFailedRuntime() {
        assertThat(evaluate(row("1", PASS, null), Stage.HTTP, 0).status()).isEqualTo(BLOCKED);
        var failed = new LocalVerification.Runtime(HASH, HASH, HASH, false, 404, null, null);
        var result = evaluate(row("1", PASS, failed), Stage.STARTUP, 0);
        assertThat(result.tests()).isEqualTo(PASSED);
        assertThat(result.startup()).isEqualTo(FAILED);
        assertThat(result.http()).isEqualTo(FAILED);
        assertThat(result.business()).isEqualTo(NOT_RUN);
        assertThat(result.status()).isEqualTo(FAILED);
        var partial = new LocalVerification.Runtime(HASH, HASH, HASH, true, 200, Map.of("a", true), null);
        assertThat(evaluate(row("1", PASS, partial), Stage.BUSINESS, 2).status()).isEqualTo(BLOCKED);
    }

    @Test void rejectsTamperingMissingRepeatOrDifferentPatch() throws Exception {
        when(run.reportId()).thenReturn(UUID.randomUUID());
        when(run.taskVersionId()).thenReturn(UUID.randomUUID());
        when(run.input()).thenReturn(new LocalRunStore.Command(null, "test", "b".repeat(40), null, null, null, null, null));
        when(run.patchSha256()).thenReturn(HASH);
        var rt = new LocalVerification.Runtime(HASH, HASH, HASH, true, 200, Map.of("a", true), null);
        var first = row("1", PASS, rt);
        var pin = pin(first, row("2", PASS, rt));
        assertThat(inspect(run, pin, json).status()).isEqualTo(PASSED);
        assertThat(inspect(run, pin(first, first), json).status()).isEqualTo(BLOCKED);
        assertThat(inspect(run, new Pin(pin.required(), HASH, pin.document()), json).status()).isEqualTo(BLOCKED);
        when(run.patchSha256()).thenReturn("e".repeat(64));
        assertThat(inspect(run, pin, json).status()).isEqualTo(BLOCKED);
    }

    private Pin pin(Trial first, Trial second) throws Exception {
        var spec = new Spec(run.reportId(), run.taskVersionId(), Stage.BUSINESS, HASH, 2, 1, List.of(first, second));
        return new Pin(Stage.BUSINESS, LocalWorkspaces.sha(json.writeValueAsBytes(spec)), json.writeValueAsString(spec));
    }

    @Test void testedPatchStillRequiresGateAndExactTree(@TempDir Path root) throws Exception {
        var store = mock(LocalRunStore.class);
        when(run.status()).thenReturn(LocalRunStore.Status.SUCCEEDED);
        when(run.id()).thenReturn(UUID.randomUUID());
        when(run.verificationId()).thenReturn(UUID.randomUUID());
        when(run.patchSha256()).thenReturn(HASH);
        when(store.passedCandidate(run.id(), HASH)).thenReturn(true);
        var archive = new LocalRunArchive(root, json);
        when(store.verification(run)).thenReturn(new LocalVerification(Stage.HTTP, FAILED, "404", HASH, null, List.of()));
        assertThatThrownBy(() -> archive.testedPatch(run, store)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("404");
        when(store.verification(run)).thenReturn(new LocalVerification(Stage.HTTP, PASSED, "", HASH, "A", List.of()));
        assertThatThrownBy(() -> archive.verifyGate(run, store, "B")).hasMessageContaining("结果树");
    }
}
