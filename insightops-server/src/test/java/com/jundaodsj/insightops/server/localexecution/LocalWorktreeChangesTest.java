package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Run;
import com.jundaodsj.insightops.server.localexecution.LocalWorktreeChanges.Command;
import com.jundaodsj.insightops.server.localexecution.LocalWorktreeChanges.TargetCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LocalWorktreeChangesTest {
    private static final String BASE = "def price():\n    return 100\n";
    private static final String CANDIDATE = "def price():\n    return 150\n";
    private static final String SCRIPT = "price.py";
    private static final String TEST = "tests/price/test_price.py";
    private record Event(UUID run, String type, String json) {}

    @TempDir Path temporary;
    private Path original;
    private Path repository;
    private Run run;
    private LocalRunStore store;
    private LocalWorktreeChanges service;
    private LocalWorkspaces workspaces;
    private LocalRunArchive archive;
    private ObjectMapper json;
    private final AtomicBoolean failReceipt = new AtomicBoolean();

    @BeforeEach
    void createTestedPatch() throws Exception {
        var workspace = UUID.randomUUID();
        var catalog = Files.createDirectory(temporary.resolve("catalog"));
        repository = Files.createDirectory(catalog.resolve("price"));
        original = Files.createDirectory(temporary.resolve("original"));
        for (var directory : List.of(repository, original)) {
            git(directory, "init", "--quiet", "-b", "editing");
            Files.writeString(directory.resolve(SCRIPT), BASE);
            Files.writeString(directory.resolve("notes.txt"), "committed\n");
            git(directory, "add", ".");
            git(directory, "commit", "--quiet", "-m", "Baseline");
        }
        String revision = git(repository, "rev-parse", "HEAD");
        workspaces = new LocalWorkspaces(new LocalExecutionProperties(catalog, temporary.resolve("run-data"),
                Files.createDirectory(temporary.resolve("maven-cache")), null, null, workspace, null, null));
        json = new ObjectMapper().findAndRegisterModules();
        archive = new LocalRunArchive(workspaces.data(), json);
        var id = UUID.randomUUID();
        var saved = archive.create(id);
        var candidate = workspaces.checkout(repository, revision, saved.resolve("workspace"), LocalProcess.ACTIVE);
        Files.writeString(candidate.resolve(SCRIPT), CANDIDATE);
        Files.createDirectories(candidate.resolve(TEST).getParent());
        Files.writeString(candidate.resolve(TEST), "def test_price():\n    assert True\n");
        var patch = workspaces.diff(candidate, LocalProcess.ACTIVE);
        Files.write(saved.resolve("artifacts/changes.patch"), patch);
        var input = new LocalRunStore.Command(UUID.randomUUID(), "price", revision, "fixture",
                "Adjust the price", List.of(SCRIPT, "tests/"), null, null);
        run = new Run(id, UUID.randomUUID(), UUID.randomUUID(), workspace, workspace, UUID.randomUUID(),
                1, "0".repeat(64), null, input, LocalRunStore.Status.SUCCEEDED, Instant.now(), Instant.now(), Instant.now(),
                false, "", UUID.randomUUID(), LocalWorkspaces.sha(patch));
        store = mock(LocalRunStore.class);
        when(store.passedCandidate(run.id(), run.patchSha256())).thenReturn(true);
        var events = new ArrayList<Event>();
        doAnswer(call -> {
            String type = call.getArgument(1);
            if (type.equals(LocalWorktreeChanges.FINISHED) && failReceipt.getAndSet(false)) {
                throw new IllegalStateException("interrupted receipt");
            }
            events.add(new Event(call.getArgument(0), type, json.writeValueAsString(call.getArgument(3))));
            return null;
        }).when(store).event(any(UUID.class), anyString(), anyString(), any());
        when(store.worktreeRecord(any(UUID.class), anyString(), nullable(UUID.class), any())).thenAnswer(call -> {
            UUID requested = call.getArgument(2);
            Class<?> type = call.getArgument(3);
            return events.reversed().stream().filter(event -> event.run().equals(call.getArgument(0)) &&
                    event.type().equals(call.getArgument(1)) &&
                    (requested == null || event.json().contains(requested.toString())))
                    .findFirst().map(event -> {
                        try { return json.readValue(event.json(), type); }
                        catch (Exception e) { throw new AssertionError(e); }
                    });
        });
        service = new LocalWorktreeChanges(workspaces, archive, store, json);
    }

    @Test
    void writesOnlyThePreviewedFilesToTheOriginalAndRecoversAnInterruptedReceipt() throws Exception {
        Files.writeString(original.resolve(SCRIPT), BASE.replace("\n", "\r\n"));
        Files.writeString(original.resolve("notes.txt"), "my staged changes\n");
        git(original, "add", "notes.txt");
        Files.writeString(original.resolve("notes.txt"), "my working changes\n");
        Files.writeString(original.resolve("private.txt"), "my untracked file\n");
        byte[] index = Files.readAllBytes(original.resolve(".git/index"));
        String head = git(original, "rev-parse", "HEAD");
        String branch = git(original, "branch", "--show-current");

        var settings = service.setTarget(run, new TargetCommand(original.toString()));
        var reopened = new LocalWorktreeChanges(workspaces, archive, store, json);
        assertThat(reopened.settings(run, false).target()).isEqualTo(settings.target());
        var preview = reopened.preview(run);
        assertThat(preview.files()).containsExactly(new LocalWorktreeChanges.PathPreview(SCRIPT, false, true),
                new LocalWorktreeChanges.PathPreview(TEST, true, true));
        assertThat(preview.diff()).contains("+    return 150");
        assertThat(original.resolve(TEST)).doesNotExist();
        assertThat(Files.readString(original.resolve(SCRIPT))).isEqualTo(BASE.replace("\n", "\r\n"));

        var command = new Command(preview.previewId());
        failReceipt.set(true);
        assertThatThrownBy(() -> reopened.confirm(run, command)).hasMessage("interrupted receipt");
        var receipt = reopened.confirm(run, command);
        assertThat(receipt.changedPaths()).containsExactly(SCRIPT, TEST);
        assertThat(reopened.confirm(run, command)).isEqualTo(receipt);
        assertThat(reopened.settings(run, false).lastApplication()).isEqualTo(receipt);
        assertThat(reopened.preview(run).files()).noneMatch(LocalWorktreeChanges.PathPreview::pending);
        assertThat(Files.readString(original.resolve(SCRIPT))).isEqualTo(CANDIDATE.replace("\n", "\r\n"));
        assertThat(Files.readString(original.resolve(TEST))).contains("def test_price");
        assertThat(Files.readAllBytes(original.resolve(".git/index"))).isEqualTo(index);
        assertThat(git(original, "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(git(original, "branch", "--show-current")).isEqualTo(branch);
        assertThat(Files.readString(original.resolve("notes.txt"))).isEqualTo("my working changes\n");
        assertThat(Files.readString(original.resolve("private.txt"))).isEqualTo("my untracked file\n");
        assertThat(Files.readString(repository.resolve(SCRIPT))).isEqualTo(BASE);
    }

    @Test
    void rejectsAStalePreviewAChangedBindingAndAnUntestedPatch() throws Exception {
        service.setTarget(run, new TargetCommand(original.toString()));
        var preview = service.preview(run);
        Files.writeString(original.resolve(SCRIPT), "def price():\n    return 275\n");
        assertThatThrownBy(() -> service.confirm(run, new Command(preview.previewId())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining(SCRIPT);
        assertThat(original.resolve(TEST)).doesNotExist();
        assertThat(Files.readString(original.resolve(SCRIPT))).contains("275");
        Files.writeString(original.resolve(SCRIPT), BASE);
        service.setTarget(run, new TargetCommand(null));
        service.setTarget(run, new TargetCommand(original.toString()));
        assertThatThrownBy(() -> service.confirm(run, new Command(preview.previewId())))
                .hasMessageContaining("原目录关联或试改补丁已变化");

        when(store.passedCandidate(eq(run.id()), eq(run.patchSha256()))).thenReturn(false);
        assertThatThrownBy(() -> service.preview(run)).hasMessageContaining("累计补丁的通过结果");
        assertThat(Files.readString(original.resolve(SCRIPT))).isEqualTo(BASE);
    }

    @Test
    void restoresTheFirstFileWhenLaterFileCannotBeWritten() throws Exception {
        var files = new LocalWorktreeFiles(original.toRealPath());
        var edited = files.inspect(List.of(new LocalWorkspaces.TextChange(SCRIPT,
                        BASE.getBytes(StandardCharsets.UTF_8), CANDIDATE.getBytes(StandardCharsets.UTF_8)),
                new LocalWorkspaces.TextChange(TEST, null, "test\n".getBytes(StandardCharsets.UTF_8))));
        Files.createDirectories(original.resolve(TEST).getParent());
        Files.writeString(original.resolve(TEST), "someone else's test\n");
        assertThatThrownBy(() -> files.apply(edited)).isInstanceOf(ResponseStatusException.class).hasMessageContaining(TEST);
        assertThat(Files.readString(original.resolve(SCRIPT))).isEqualTo(BASE);
        assertThat(Files.readString(original.resolve(TEST))).isEqualTo("someone else's test\n");
    }

    private static String git(Path directory, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-c", "core.autocrlf=false", "-c", "commit.gpgsign=false",
                "-c", "user.name=Local Test", "-c", "user.email=test@localhost"));
        command.addAll(List.of(args));
        var result = LocalProcess.run(command, directory, Duration.ofSeconds(20), 64 * 1024,
                Map.of("GIT_TERMINAL_PROMPT", "0"), LocalProcess.ACTIVE, null);
        assertThat(result.ok()).as(result.text()).isTrue();
        return result.text().strip();
    }
}
