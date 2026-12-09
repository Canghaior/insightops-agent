package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Command;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Run;
import com.jundaodsj.insightops.server.localexecution.LocalRunStore.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LocalWorktreeApplicationTest {
    private static final String FILE = "backend/rule.py";
    private static final String BEFORE = "limit = 1\n";
    private static final String AFTER = "limit = 2\n";

    @TempDir Path temporary;
    private Path checkout;
    private Path target;
    private LocalRunStore store;
    private Run run;
    private LocalWorktreeApplication applications;

    @BeforeEach
    void prepareTrialAndSeparateWorktree() throws Exception {
        var owner = UUID.randomUUID();
        var id = UUID.randomUUID();
        var catalog = Files.createDirectory(temporary.resolve("catalog"));
        var repository = baseline(catalog.resolve("trial"));
        var revision = git(repository, "rev-parse", "HEAD");
        git(repository, "branch", "qa/preview");
        checkout = baseline(temporary.resolve("original"));
        target = checkout.resolve(FILE);
        Files.writeString(checkout.resolve("notes.txt"), "Existing working change\n");

        var json = new ObjectMapper().findAndRegisterModules();
        var config = new LocalExecutionProperties(catalog, temporary.resolve("data"),
                Files.createDirectory(temporary.resolve("maven-cache")), null, null, owner, null, null);
        var workspaces = new LocalWorkspaces(config);
        var archive = new LocalRunArchive(workspaces.data(), json);
        var trial = archive.create(id);
        var candidate = workspaces.checkout(repository, revision, trial.resolve("workspace"), LocalProcess.ACTIVE);
        Files.writeString(candidate.resolve(FILE), AFTER);
        var patch = workspaces.diff(candidate, LocalProcess.ACTIVE);
        Files.write(trial.resolve("artifacts/changes.patch"), patch);
        String sha = LocalWorkspaces.sha(patch);
        var input = new Command(UUID.randomUUID(), "trial", revision, "deepseek-flash",
                "Adjust the rule", List.of(FILE), null, null);
        run = new Run(id, UUID.randomUUID(), UUID.randomUUID(), owner, owner, null, null, null, null,
                input, Status.SUCCEEDED, Instant.now(), Instant.now(), Instant.now(), false, "", UUID.randomUUID(), sha);
        store = mock(LocalRunStore.class);
        when(store.passedCandidate(id, sha)).thenReturn(true);
        var branches = new LocalBranchChanges(workspaces, archive, store, json);
        applications = new LocalWorktreeApplication(workspaces.data(), branches, store, json);
        var approval = new LocalWorktreeApplication.Approval(id, sha, "trial", "qa/preview",
                checkout.toString(), FILE);
        json.writeValue(workspaces.data().resolve(LocalWorktreeApplication.APPROVAL_FILENAME).toFile(), approval);
    }

    @Test
    void appliesTestedBytesOnceAndPreservesTheExistingCheckout() throws Exception {
        var index = Files.readAllBytes(checkout.resolve(".git/index"));
        var originalHead = git(checkout, "rev-parse", "HEAD");

        var receipt = applications.apply(run, run.patchSha256());
        assertThat(receipt.changed()).isTrue();
        assertThat(Files.readString(target)).isEqualTo(AFTER);
        assertThat(Files.readString(checkout.resolve("notes.txt"))).isEqualTo("Existing working change\n");
        assertThat(Files.readAllBytes(checkout.resolve(".git/index"))).isEqualTo(index);
        assertThat(git(checkout, "rev-parse", "HEAD")).isEqualTo(originalHead);

        assertThat(applications.apply(run, run.patchSha256()).changed()).isFalse();
        verify(store).event(eq(run.id()), eq("WORKTREE_PATCH_APPLIED"), any(), eq(receipt));
    }

    @Test
    void rejectsAChangedOriginalFile() throws Exception {
        Files.writeString(target, "limit = 3\n");
        assertThatThrownBy(() -> applications.apply(run, run.patchSha256()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(Files.readString(target)).isEqualTo("limit = 3\n");
    }

    @Test
    void rejectsAPatchThatDoesNotMatchTheApproval() throws Exception {
        assertThatThrownBy(() -> applications.apply(run, "0".repeat(64)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(Files.readString(target)).isEqualTo(BEFORE);
    }

    private Path baseline(Path root) throws IOException, InterruptedException {
        Files.createDirectories(root.resolve("backend"));
        git(root, "init", "--quiet", "-b", "editing");
        Files.writeString(root.resolve(FILE), BEFORE);
        Files.writeString(root.resolve("notes.txt"), "Baseline\n");
        git(root, "add", "--", FILE, "notes.txt");
        git(root, "commit", "--quiet", "-m", "Baseline");
        return root.toRealPath();
    }

    private static String git(Path root, String... args) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("git", "-c", "user.name=InsightOps", "-c", "user.email=test@localhost",
                "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false", "-C", root.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertThat(process.waitFor()).withFailMessage(output).isZero();
        return output;
    }
}
