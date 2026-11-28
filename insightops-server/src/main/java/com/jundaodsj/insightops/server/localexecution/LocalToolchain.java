package com.jundaodsj.insightops.server.localexecution;

import java.util.List;

enum LocalToolchain {
    MAVEN("Maven", List.of("pom.xml")),
    PYTEST("Python / pytest", List.of("pyproject.toml", "pytest.ini", "setup.cfg", "tox.ini", "requirements.txt", "setup.py")),
    CMAKE("C / C++ · CMake / CTest", List.of("CMakeLists.txt"));

    private final String label;
    private final List<String> manifests;

    LocalToolchain(String label, List<String> manifests) {
        this.label = label;
        this.manifests = manifests;
    }

    String label() { return label; }
    List<String> manifests() { return manifests; }
}
