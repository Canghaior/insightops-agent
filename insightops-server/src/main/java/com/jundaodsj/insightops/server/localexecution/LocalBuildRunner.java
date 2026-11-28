package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class LocalBuildRunner {
    private static final int MAX_ARTIFACT = 2 * 1024 * 1024;
    private static final int MAX_TOTAL = 12 * 1024 * 1024;
    private static final Duration DOCKER_CONTROL_TIMEOUT = Duration.ofSeconds(10);
    private static final List<String> DOCKER = List.of("docker", "--host", LocalProcess.WINDOWS
            ? "npipe:////./pipe/dockerDesktopLinuxEngine" : "unix:///var/run/docker.sock");

    record Build(String label, String patchSha256, String imageId, Path artifacts, LocalProcess.Result execution,
                 List<Path> xml, String collectionNote, List<String> command, LocalToolchain toolchain) {}

    private final LocalExecutionProperties config;
    private final LocalWorkspaces workspaces;
    private final ObjectMapper json;

    LocalBuildRunner(LocalExecutionProperties config, LocalWorkspaces workspaces, ObjectMapper json) {
        this.config = config;
        this.workspaces = workspaces;
        this.json = json;
    }

    boolean hasMultiLanguageImage() { return !config.toolchainImage().isEmpty(); }

    String freezeMultiLanguageImage(BooleanSupplier active) throws IOException {
        if (!hasMultiLanguageImage()) throw new IllegalArgumentException("当前实例未配置 Python 和 C/C++ 验证镜像。");
        var inspect = inspectImage(workspaces.data(), active, config.toolchainImage());
        if (!imageAvailable(inspect)) {
            throw new IllegalArgumentException("无法取得本机 Python 和 C/C++ 验证镜像，请检查 Docker 和镜像配置。");
        }
        return inspect.text().strip();
    }

    Build run(UUID id, String label, String patchSha, LocalRepositoryFiles files, Path runDirectory,
              LocalBuildPlan plan, LocalToolchainSnapshot frozen, BooleanSupplier active) throws IOException {
        var testArgs = plan.command();
        boolean maven = plan.toolchain() == LocalToolchain.MAVEN;
        var artifacts = Files.createDirectory(runDirectory.resolve("artifacts").resolve(label));
        var snapshot = Files.createDirectories(runDirectory.resolve("builds").resolve(label));
        files.snapshot(snapshot);
        final var name = name(id, label);
        var inspect = inspectImage(snapshot, active, maven ? config.mavenImage() : frozen.imageId());
        if (!imageAvailable(inspect)) {
            Files.write(artifacts.resolve("docker-image.log"), inspect.bytes());
            throw new IOException("本机 Docker 未就绪或指定的 " + plan.toolchain().label() + " 镜像不可用。");
        }
        String image = inspect.text().strip();
        var command = new ArrayList<>(DOCKER);
        command.addAll(List.of("run", "--rm", "--pull=never", "--name", name, "--network=none", "--cap-drop=ALL",
                "--security-opt=no-new-privileges", "--pids-limit=256", "--memory=2g", "--cpus=2", "--read-only",
                "--tmpfs", "/tmp:rw,nosuid,nodev", "--workdir", "/project", "--env", "HOME=/tmp"));
        Path evidenceOutput = null;
        if (maven) {
            command.addAll(List.of("--mount", "type=bind,source=" + snapshot + ",target=/project",
                    "--mount", "type=bind,source=" + workspaces.mavenRepository() + ",target=/offline-repo,readonly"));
        } else {
            evidenceOutput = Files.createDirectory(snapshot.resolveSibling(label + "-junit"));
            command.addAll(List.of("--mount", "type=bind,source=" + snapshot + ",target=/project,readonly",
                    "--mount", "type=bind,source=" + evidenceOutput + ",target=/evidence",
                    "--env", "PYTHONDONTWRITEBYTECODE=1", "--env", "PYTHONPATH=/project:/project/src"));
            if (plan.toolchain() == LocalToolchain.CMAKE) {
                command.addAll(List.of("--tmpfs", "/ctest-build:rw,nosuid,nodev,exec"));
            }
        }
        command.addAll(List.of("--entrypoint", testArgs.getFirst(), image));
        command.addAll(testArgs.subList(1, testArgs.size()));
        json.writeValue(artifacts.resolve("launch.json").toFile(), Map.of("container", name, "imageId", image,
                "requestedAt", Instant.now().toString(), "patchSha256", patchSha, "dockerArguments", command,
                maven ? "mavenArguments" : "testArguments", testArgs, "toolchain", plan.toolchain(), "network", "none"));

        var log = artifacts.resolve(maven ? "maven.log" : "build.log");
        LocalProcess.Result result;
        try {
            result = LocalProcess.run(command, snapshot, config.buildTimeout(), MAX_ARTIFACT, Map.of(), active, log);
        } finally {
            cleanup(name);
        }
        if (!Files.exists(log) || Files.size(log) == 0) Files.write(log, result.bytes());
        Map<String, Object> observed = new LinkedHashMap<>();
        observed.put("command", testArgs);
        observed.put("startedAt", result.startedAt().toString());
        observed.put("endedAt", result.endedAt().toString());
        if (result.exitCode() != null) observed.put("exitCode", result.exitCode());
        json.writeValue(artifacts.resolve("command.json").toFile(), observed);
        json.writeValue(artifacts.resolve("outcome.json").toFile(), Map.of("end", result.end().name(),
                maven ? "mavenLogTruncated" : "buildLogTruncated", result.truncated(), "logByteLimit", MAX_ARTIFACT));

        List<Path> xml = new ArrayList<>();
        String note = "";
        try {
            if (maven) collectReports(snapshot, artifacts, xml);
            else note = collectJUnit(evidenceOutput, artifacts, xml, plan.toolchain(), result);
        } catch (IOException e) {
            note = e.getMessage();
        }
        if (result.truncated()) note = (note + " 构建日志超过 2 MiB，已保留开头。 ").strip();
        return new Build(label, patchSha, image, artifacts, result, List.copyOf(xml), note, testArgs, plan.toolchain());
    }

    private static LocalProcess.Result inspectImage(Path directory, BooleanSupplier active, String image) throws IOException {
        return docker(directory, active, "image", "inspect", image, "--format", "{{.Id}}");
    }

    private static boolean imageAvailable(LocalProcess.Result inspect) {
        return inspect.ok() && inspect.text().strip().matches("sha256:[0-9a-f]{64}");
    }

    private static String collectJUnit(Path output, Path artifacts, List<Path> saved, LocalToolchain toolchain,
                                       LocalProcess.Result result) throws IOException {
        if (!Files.isDirectory(output, LinkOption.NOFOLLOW_LINKS) || !output.toRealPath().equals(output)) {
            throw new IOException("测试结果目录经过链接或已不可用。");
        }
        Path xml = output.resolve("tests.xml");
        if (Files.exists(xml, LinkOption.NOFOLLOW_LINKS)) {
            if (!ordinary(xml) || Files.size(xml) < 1 || Files.size(xml) > MAX_ARTIFACT) {
                throw new IOException("JUnit 原件超过大小限制或指向结果目录以外。");
            }
            saved.add(Files.copy(xml, artifacts.resolve("tests.xml")));
            return "";
        }
        if (result.end() != LocalProcess.End.EXITED) return "构建进程在生成测试原件前结束。";
        if (toolchain == LocalToolchain.CMAKE) {
            Path stage = output.resolve("stage");
            if (ordinary(stage) && Files.size(stage) <= 10) {
                return switch (Files.readString(stage)) {
                    case "configure" -> "CMake 配置失败，未执行 CTest。";
                    case "compile" -> "C/C++ 编译失败，未执行 CTest。";
                    default -> "CTest 未产生 JUnit XML，请核对是否注册测试及运行日志。";
                };
            }
        }
        return "构建未取得 JUnit XML，请查看执行日志。";
    }

    private static boolean ordinary(Path path) throws IOException {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && path.toRealPath().equals(path);
    }

    private static void collectReports(Path snapshot, Path artifacts, List<Path> saved) throws IOException {
        var folder = snapshot.resolve("target/surefire-reports");
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) || !folder.toRealPath().equals(folder)) {
            throw new IOException("Surefire 输出目录指向了构建副本之外或经过链接。");
        }
        long total = Files.size(artifacts.resolve("maven.log")) + Files.size(artifacts.resolve("command.json"));
        try (var children = Files.list(folder)) {
            for (var item : children.filter(p -> p.getFileName().toString().matches("TEST-[A-Za-z0-9_.\\-$]{1,230}\\.xml"))
                    .sorted().toList()) {
                if (!Files.isRegularFile(item, LinkOption.NOFOLLOW_LINKS) || !item.toRealPath().equals(item)) {
                    throw new IOException("Surefire XML 指向了其他位置。");
                }
                long size = Files.size(item);
                total += size;
                if (size < 1 || size > MAX_ARTIFACT || total > MAX_TOTAL || saved.size() >= 40) {
                    throw new IOException("Surefire 原件超过工程证据支持的文件数或字节上限。");
                }
                saved.add(Files.copy(item, artifacts.resolve(item.getFileName())));
            }
        }
    }

    void recover(UUID id) {
        cleanup(name(id, "baseline"));
        cleanup(name(id, "baseline-with-new-tests"));
        for (int attempt = 1; attempt <= 3; attempt++) cleanup(name(id, "candidate-" + attempt));
    }

    private void cleanup(String name) {
        try {
            docker(workspaces.data(), LocalProcess.ACTIVE, "rm", "-f", name);
        } catch (IOException ignored) {
            // A finished --rm container is already gone. Startup recovery retries known run containers.
        }
    }

    private static LocalProcess.Result docker(Path directory, BooleanSupplier active, String... args) throws IOException {
        var command = new ArrayList<>(DOCKER);
        command.addAll(List.of(args));
        return LocalProcess.run(command, directory, DOCKER_CONTROL_TIMEOUT, 24_000, Map.of(), active, null);
    }

    private static String name(UUID id, String label) { return "insightops-exec-" + id + "-" + label; }
}
