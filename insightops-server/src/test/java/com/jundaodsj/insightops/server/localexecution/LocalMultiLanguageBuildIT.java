package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.report.application.BuildEvidence.Counts;
import com.jundaodsj.insightops.report.application.BuildEvidence.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "INSIGHTOPS_TEST_TOOLCHAIN_IMAGE", matches = ".+")
class LocalMultiLanguageBuildIT {
    @TempDir Path temp;

    @Test
    void runsBothSidesAndFailureCasesWithTheConfiguredContainer() throws Exception {
        Path samples = Path.of(System.getenv("INSIGHTOPS_TEST_TOOLCHAIN_SAMPLES"));
        Path root = temp.toRealPath();
        Path catalog = Files.createDirectory(root.resolve("catalog"));
        UUID tenant = UUID.randomUUID();
        var json = new ObjectMapper();
        var config = new LocalExecutionProperties(catalog, root.resolve("data"), Files.createDirectory(root.resolve("cache")),
                null, Duration.ofMinutes(1), tenant, null, System.getenv("INSIGHTOPS_TEST_TOOLCHAIN_IMAGE"));
        var workspaces = new LocalWorkspaces(config);
        var runner = new LocalBuildRunner(config, workspaces, json);
        var evidence = new LocalBuildEvidence(null, null, json);
        String image = runner.freezeMultiLanguageImage(LocalProcess.ACTIVE);

        for (var id : List.of("python-pytest", "c-cmake", "cpp-cmake")) {
            git(catalog, "clone", "--quiet", "--no-hardlinks", "--", samples.resolve(id).toString(), id);
            var registered = catalog.resolve(id);
            var toolchain = id.equals("python-pytest") ? LocalToolchain.PYTEST : LocalToolchain.CMAKE;
            var plan = new LocalBuildPlan(LocalBuildPlan.Mode.ALL_TESTS, List.of(), toolchain);
            try {
                var base = build(workspaces, runner, evidence, registered, tenant, id, "main", plan, image, Role.BASELINE);
                var fixed = build(workspaces, runner, evidence, registered, tenant, id, "reference-fix", plan, image, Role.CANDIDATE);
                assertThat(base.counts()).as("%s baseline: %s", id, base.build().execution().text())
                        .isEqualTo(new Counts(2, 1, 0, 0));
                assertThat(fixed.counts()).as("%s candidate: %s", id, fixed.build().execution().text())
                        .isEqualTo(new Counts(3, 0, 0, 0));
                assertThat(fixed.passed()).isTrue();
                assertThat(LocalBuildEvidence.preservesBaseline(base, fixed)).isTrue();
                assertThat(LocalRegressionComparison.compareJUnit(base, fixed).failedThenPassed()).isEqualTo(1);
                var empty = build(workspaces, runner, evidence, registered, tenant, id, "zero-tests", plan, image, Role.BASELINE);
                assertThat(empty.passed()).isFalse();
                assertThat(empty.ran()).isZero();
                if (toolchain == LocalToolchain.CMAKE) {
                    var broken = build(workspaces, runner, evidence, registered, tenant, id, "compile-failure", plan, image, Role.BASELINE);
                    assertThat(broken.issue()).contains("编译失败");
                    assertThat(broken.ran()).isZero();
                } else {
                    var skipped = build(workspaces, runner, evidence, registered, tenant, id, "all-skipped", plan, image, Role.BASELINE);
                    assertThat(skipped.build().execution().exitCode()).isZero();
                    assertThat(skipped.passed()).isFalse();
                    assertThat(skipped.ran()).isZero();
                }
            } finally {
                git(registered, "checkout", "--quiet", "main");
            }
        }
    }

    private LocalBuildEvidence.Observed build(LocalWorkspaces workspaces, LocalBuildRunner runner, LocalBuildEvidence evidence,
            Path repo, UUID tenant, String name, String ref, LocalBuildPlan plan, String image, Role role) throws Exception {
        if (ref.equals("main")) git(repo, "checkout", "--quiet", ref);
        else git(repo, "checkout", "--quiet", "--detach", "origin/" + ref);
        var entry = workspaces.check(tenant, name, LocalProcess.ACTIVE);
        assertThat(entry.toolchains()).containsExactly(plan.toolchain());
        var frozen = workspaces.freeze(tenant, entry, plan.toolchain(), image, LocalProcess.ACTIVE);
        Path run = Files.createDirectory(workspaces.data().resolve(name + "-" + ref));
        Files.createDirectory(run.resolve("artifacts"));
        Path checkout = workspaces.prepareToolchain(repo, entry.revision(), frozen, run, LocalProcess.ACTIVE);
        var result = runner.run(UUID.randomUUID(), "baseline", "", new LocalRepositoryFiles(checkout, List.of(), plan.toolchain()),
                run, plan, frozen, LocalProcess.ACTIVE);
        return evidence.inspect(null, null, result, role, entry.revision());
    }

    private static void git(Path cwd, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-c", "core.autocrlf=false"));
        command.addAll(List.of(args));
        var result = LocalProcess.run(command, cwd, Duration.ofSeconds(30), 16_000, Map.of(), LocalProcess.ACTIVE, null);
        assertThat(result.ok()).as(result.text()).isTrue();
    }
}
