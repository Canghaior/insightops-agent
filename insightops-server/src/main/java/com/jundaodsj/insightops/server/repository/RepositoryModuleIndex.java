package com.jundaodsj.insightops.server.repository;

import com.jundaodsj.insightops.businesssystem.application.MavenPomFacts;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

record RepositoryModuleIndex(List<Module> modules, List<Relationship> relationships) {
    private static final Set<String> MANIFESTS = Set.of(
            "pom.xml", "package.json", "build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts", "go.mod", "Cargo.toml", "pyproject.toml", "composer.json", "Gemfile");

    static RepositoryModuleIndex from(List<String> paths, Map<String, String> files) {
        var manifests = new TreeMap<String, List<String>>();
        manifests.put(".", new ArrayList<>());
        paths.forEach(path -> {
            String filename = path.substring(path.lastIndexOf('/') + 1);
            if (MANIFESTS.contains(filename) || filename.endsWith(".csproj")) {
                manifests.computeIfAbsent(directory(path), key -> new ArrayList<>()).add(filename);
            }
        });
        var counts = new HashMap<String, Integer>();
        paths.forEach(path -> {
            String dir = directory(path);
            while (!manifests.containsKey(dir)) dir = directory(dir);
            counts.merge(dir, 1, Integer::sum);
        });

        var modules = new ArrayList<Module>();
        var poms = new TreeMap<String, MavenPomFacts.ModuleManifest>();
        var coordinates = new HashMap<String, List<String>>();
        for (var entry : manifests.entrySet()) {
            String module = entry.getKey();
            String pomPath = join(module, "pom.xml");
            String coordinate = "";
            String mavenStatus = "NO_POM";
            if (entry.getValue().contains("pom.xml")) {
                mavenStatus = "UNPARSED";
                String xml = files.get(pomPath);
                if (xml != null && xml.length() <= 1_048_576) {
                    try {
                        var pom = MavenPomFacts.moduleManifest(xml.getBytes(StandardCharsets.UTF_8));
                        poms.put(module, pom);
                        coordinate = pom.coordinate();
                        mavenStatus = "DECLARATIONS_PARSED";
                        if (!coordinate.isEmpty()) {
                            coordinates.computeIfAbsent(coordinate, key -> new ArrayList<>()).add(module);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // The original is still available for a line read.
                    }
                }
            }
            modules.add(new Module(module, List.copyOf(entry.getValue()), counts.getOrDefault(module, 0),
                    coordinate, mavenStatus));
        }

        var relationships = new ArrayList<Relationship>();
        poms.forEach((module, pom) -> {
            String pomPath = join(module, "pom.xml");
            for (var child : pom.modules()) {
                String target = relativeModule(module, child.value());
                String declared = child.value().length() <= RepositorySnapshot.MAX_PATH ? child.value() : "路径超长";
                relationships.add(new Relationship(
                        target != null && manifests.containsKey(target) ? "MAVEN_MODULE" : "MAVEN_MODULE_UNRESOLVED",
                        module, target != null ? target : declared, pomPath, child.line()));
            }
            for (var dependency : pom.dependencies()) {
                var targets = coordinates.getOrDefault(dependency.value(), List.of());
                if (targets.size() == 1 && !module.equals(targets.getFirst())) {
                    relationships.add(new Relationship("MAVEN_DEPENDENCY", module, targets.getFirst(), pomPath, dependency.line()));
                }
            }
        });
        return new RepositoryModuleIndex(List.copyOf(modules), List.copyOf(relationships));
    }

    private static String directory(String path) {
        int separator = path.lastIndexOf('/');
        return separator < 0 ? "." : path.substring(0, separator);
    }

    private static String join(String directory, String filename) {
        return ".".equals(directory) ? filename : directory + "/" + filename;
    }

    private static String relativeModule(String directory, String path) {
        if (path.length() > RepositorySnapshot.MAX_PATH || path.startsWith("/")
                || path.contains("\\") || path.contains(":") || path.contains("$")
                || path.codePoints().anyMatch(Character::isISOControl)) return null;
        String relative = path.endsWith("/pom.xml") ? path.substring(0, path.length() - 8) : path;
        var parts = new ArrayDeque<String>();
        for (String segment : join(directory, relative).split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) continue;
            if ("..".equals(segment)) {
                if (parts.isEmpty()) return null;
                parts.removeLast();
            } else {
                parts.addLast(segment);
            }
        }
        return parts.isEmpty() ? "." : String.join("/", parts);
    }

    record Module(String path, List<String> manifests, int fileCount, String mavenCoordinate, String mavenStatus) {}

    record Relationship(String kind, String from, String to, String path, int line) {}
}
