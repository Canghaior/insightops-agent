package com.jundaodsj.insightops.server.localexecution;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

record LocalBuildPlan(Mode mode, List<String> testClasses, LocalToolchain toolchain) {
    enum Mode { ALL_TESTS, SELECTED_CLASSES }
    static final LocalBuildPlan ALL = new LocalBuildPlan(Mode.ALL_TESTS, List.of());
    private static final Pattern CLASS = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    LocalBuildPlan(Mode mode, List<String> testClasses) {
        this(mode, testClasses, LocalToolchain.MAVEN);
    }

    LocalBuildPlan {
        if (mode == null) throw new IllegalArgumentException("请选择构建方案。");
        toolchain = toolchain == null ? LocalToolchain.MAVEN : toolchain;
        testClasses = testClasses == null ? List.of() : testClasses;
        if (toolchain != LocalToolchain.MAVEN && mode == Mode.SELECTED_CLASSES) {
            throw new IllegalArgumentException("按类选择测试只适用于 Maven。");
        }
        if (mode == Mode.ALL_TESTS && !testClasses.isEmpty()) throw new IllegalArgumentException("默认测试方案不接受类选择器。");
        if (mode == Mode.SELECTED_CLASSES && (testClasses.isEmpty() || testClasses.size() > 12)) {
            throw new IllegalArgumentException("请选择 1 至 12 个测试类。");
        }
        for (String name : testClasses) {
            if (name == null || name.length() > 160 || !CLASS.matcher(name).matches()) {
                throw new IllegalArgumentException("只接受测试类名或完整 Java 类名。");
            }
        }
        testClasses = testClasses.stream().distinct().toList();
    }

    List<String> command() {
        if (toolchain == LocalToolchain.PYTEST) {
            return List.of("python3", "-m", "pytest", "-p", "no:cacheprovider", "-o", "junit_family=xunit2",
                    "--junitxml=/evidence/tests.xml");
        }
        if (toolchain == LocalToolchain.CMAKE) {
            return List.of("/bin/sh", "-ec", """
                    printf configure > /evidence/stage
                    cmake -S /project -B /ctest-build -DBUILD_TESTING=ON
                    printf compile > /evidence/stage
                    cmake --build /ctest-build --parallel 2
                    printf test > /evidence/stage
                    ctest --test-dir /ctest-build --output-on-failure --no-tests=error --output-junit /evidence/tests.xml
                    """);
        }
        var args = new ArrayList<>(List.of("mvn", "-B", "-ntp", "-o", "-Dstyle.color=never", "-Dmaven.repo.local=/offline-repo"));
        if (mode == Mode.SELECTED_CLASSES) args.add("-Dtest=" + String.join(",", testClasses));
        args.add("test");
        return List.copyOf(args);
    }
}
