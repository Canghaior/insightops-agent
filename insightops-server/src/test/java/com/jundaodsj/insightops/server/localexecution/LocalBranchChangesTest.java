package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.jundaodsj.insightops.server.localexecution.LocalBranchChanges.Command;
import com.jundaodsj.insightops.server.localexecution.LocalBranchChanges.Selection;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Event;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Run;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LocalBranchChangesTest {
    @TempDir Path temporary;

    @Test
    void previewsBeforeChangingARefRecoversAReceiptAndRevertsWithoutLosingLaterCommits() throws Exception {
        var owner = UUID.randomUUID();
        var id = UUID.randomUUID();
        var catalog = Files.createDirectory(temporary.resolve("catalog"));
        var repository = Files.createDirectory(catalog.resolve("receipt"));
        git(repository, "init", "--quiet", "-b", "editing");
        Files.writeString(repository.resolve("Rule.java"), "class Rule {}\n");
        git(repository, "add", "Rule.java");
        git(repository, "commit", "--quiet", "-m", "Baseline");
        String original = git(repository, "rev-parse", "HEAD");
        git(repository, "branch", "qa/apply");
        git(repository, "branch", "qa/stale");
        Files.writeString(repository.resolve("personal.txt"), "Unsaved work\n");

        var workspaces = new LocalWorkspaces(new LocalExecutionProperties(catalog, temporary.resolve("data"),
                Files.createDirectory(temporary.resolve("maven-cache")), null, null, owner, null, null));
        var json = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var archive = new LocalRunArchive(workspaces.data(), json);
        var trial = archive.create(id);
        var candidate = workspaces.checkout(repository, original, trial.resolve("workspace"), LocalProcess.ACTIVE);
        Files.writeString(candidate.resolve("Rule.java"), "class Rule { int received; }\n");
        var patch = workspaces.diff(candidate, LocalProcess.ACTIVE);
        Files.write(trial.resolve("artifacts/changes.patch"), patch);
        String sha = LocalWorkspaces.sha(patch);
        var start = new LocalRunStore.Command(UUID.randomUUID(), "receipt", original, "gpt-6.2-astra",
                "Adjust the receipt", List.of("src/main/"), null, null);
        var run = new Run(id, UUID.randomUUID(), UUID.randomUUID(), owner, owner, UUID.randomUUID(), 1, "0".repeat(64),
                null, start, LocalRunStore.Status.SUCCEEDED, Instant.now(), Instant.now(), Instant.now(), false, "", UUID.randomUUID(), sha);
        var store = mock(LocalRunStore.class);
        var events = new ArrayList<Event>();
        var missingFinish = new AtomicBoolean(true);
        when(store.passedCandidate(id, sha)).thenReturn(true);
        when(store.branchEvents(id)).thenAnswer(call -> List.copyOf(events));
        doAnswer(call -> {
            String type = call.getArgument(1);
            if (type.equals("GIT_CHANGE_FINISHED") && missingFinish.getAndSet(false)) throw new IllegalStateException("interrupted receipt");
            Map<String, Object> details = json.convertValue(call.getArgument(3), new TypeReference<>() {});
            events.add(new Event(events.size() + 1L, type, call.getArgument(2), details, Instant.now()));
            return null;
        }).when(store).event(eq(id), anyString(), anyString(), any());
        var service = new LocalBranchChanges(workspaces, archive, store, json);
        assertThat(service.branches(run, "receipt")).anyMatch(branch -> branch.name().equals("editing") && branch.checkedOut());
        assertThatThrownBy(() -> service.preview(run, new Selection("receipt", "editing", null)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("正被工作区检出");

        var stale = service.preview(run, new Selection("receipt", "qa/stale", null));
        git(repository, "switch", "--quiet", "qa/stale");
        git(repository, "commit", "--quiet", "--allow-empty", "-m", "Moved since preview");
        String moved = git(repository, "rev-parse", "HEAD");
        git(repository, "switch", "--quiet", "editing");
        assertThatThrownBy(() -> service.confirm(run, new Command(UUID.randomUUID(), stale.plan())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("提交已变更");
        assertThat(git(repository, "rev-parse", "qa/stale")).isEqualTo(moved);

        var preview = service.preview(run, new Selection("receipt", "qa/apply", null));
        assertThat(preview.testedTree()).isTrue();
        assertThat(preview.paths()).containsExactly("Rule.java");
        assertThat(preview.diff()).contains("+class Rule { int received; }");
        assertThat(git(repository, "rev-parse", "qa/apply")).isEqualTo(original);
        var command = new Command(UUID.randomUUID(), preview.plan());
        assertThatThrownBy(() -> service.confirm(run, command)).hasMessage("interrupted receipt");
        var applied = service.confirm(run, command);
        assertThat(applied.state()).isEqualTo(LocalBranchChanges.State.COMMITTED);
        assertThat(git(repository, "rev-parse", "qa/apply^")).isEqualTo(original);
        assertThat(git(repository, "rev-parse", "qa/apply")).isEqualTo(applied.commit());

        git(repository, "switch", "--quiet", "qa/apply");
        Files.writeString(repository.resolve("Later.md"), "Independent work\n");
        git(repository, "add", "Later.md");
        git(repository, "commit", "--quiet", "-m", "Subsequent work");
        String later = git(repository, "rev-parse", "HEAD");
        git(repository, "switch", "--quiet", "editing");
        var rollback = service.preview(run, new Selection("receipt", "qa/apply", applied.id()));
        assertThat(rollback.diff()).contains("+class Rule {}");
        var reverted = service.confirm(run, new Command(UUID.randomUUID(), rollback.plan()));
        assertThat(reverted.state()).isEqualTo(LocalBranchChanges.State.COMMITTED);
        assertThat(git(repository, "rev-parse", "qa/apply^")).isEqualTo(later);
        assertThat(git(repository, "show", "qa/apply:Rule.java")).isEqualTo("class Rule {}");
        assertThat(git(repository, "show", "qa/apply:Later.md")).isEqualTo("Independent work");
        assertThat(git(repository, "rev-parse", "HEAD")).isEqualTo(original);
        assertThat(Files.readString(repository.resolve("personal.txt"))).isEqualTo("Unsaved work\n");
        assertThat(service.history(run)).containsExactly(applied, reverted);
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

    @Test
    void jsonbReceiptTimesSurviveReplayIncludingTheLastNanosecondOfASecond() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules().enable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var store = new LocalRunStore(null, mapper);
        for (int nanos : List.of(713863300, 727072400, 999999999, 0, 1)) {
            var at = Instant.ofEpochSecond(1797107000L, nanos);
            var original = new LocalBranchChanges.Change(UUID.randomUUID(), null, "commit",
                    LocalBranchChanges.State.COMMITTED, "ok", at);
            var details = store.readDetails(mapper.writeValueAsString(original));
            assertThat(mapper.convertValue(details, LocalBranchChanges.Change.class)).isEqualTo(original);
        }
    }
}
