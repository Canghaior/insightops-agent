package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.model.application.AgentPlanningModelGateway.PlannedToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalRepositoryFilesTest {
    @TempDir Path temporary;

    @Test
    void keepsWritesInTheSelectedWorkspaceAndChecksThePreviousFile() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Path main = Files.createDirectories(workspace.resolve("src/main/java")).resolve("Rule.java");
        Path test = Files.createDirectories(workspace.resolve("src/test/java")).resolve("RuleTest.java");
        Files.writeString(main, "class Rule {}\n");
        Files.writeString(test, "class RuleTest {}\n");
        var files = new LocalRepositoryFiles(workspace, LocalRepositoryFiles.writeScopes(List.of("src/main/", "src/test/")));
        var initial = files.read("src/main/java/Rule.java", 1, 10);

        assertThatThrownBy(() -> files.write("src/main/java/../Rule.java", "", "broken"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.write("pom.xml", "", "broken"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("授权");
        assertThatThrownBy(() -> files.write("src/main/java/Rule.java", "", "broken"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
        assertThatThrownBy(() -> files.write("src/test/java/RuleTest.java", LocalWorkspaces.sha(Files.readAllBytes(test)), "broken"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("保留已有测试");

        assertThat(files.write("src/main/java/Rule.java", initial.sha256(), "class Rule { int size; }\n").created()).isFalse();
        var newTest = files.write("src/test/java/RuleRegressionTest.java", "", "class RuleRegressionTest {}\n");
        assertThat(newTest.created()).isTrue();
        assertThat(files.search("src", "RuleRegressionTest", 1).matches()).hasSize(1);
        assertThat(Files.readString(main)).contains("int size");
        assertThat(Files.readString(test)).isEqualTo("class RuleTest {}\n");
    }

    @Test
    void pagesFileAndContentSearchWithoutLosingMatches() throws Exception {
        var root = temporary.toRealPath();
        var source = Files.createDirectories(root.resolve("src/main/java"));
        for (int i = 0; i < 165; i++) Files.writeString(source.resolve("Path%03d.java".formatted(i)), "needle\n");
        var files = new LocalRepositoryFiles(root, List.of());
        assertThat(files.list("", "", 1).nextPage()).isEqualTo(2);
        assertThat(files.list("", "", 2).paths()).hasSize(5).startsWith("src/main/java/Path160.java");
        assertThat(files.list("", "path164", 1).paths()).containsExactly("src/main/java/Path164.java");
        assertThat(files.search("", "needle", 2).matches()).hasSize(24);
        assertThat(files.search("", "needle", 2).matches().getFirst().path()).endsWith("/Path024.java");
        assertThat(files.search("", "needle", 7).nextPage()).isNull();
    }

    @Test
    void rejectsEntireGroupOnAStaleHashAndCanRefineANewTest() throws Exception {
        var root = temporary.toRealPath();
        var source = Files.createDirectories(root.resolve("src/main")).resolve("Rule.java");
        Files.writeString(source, "old");
        var files = new LocalRepositoryFiles(root, List.of("src/main/", "src/test/"));
        var added = new LocalRepositoryFiles.Edit("src/test/NewTest.java", "", "test");
        var stale = new LocalRepositoryFiles.Edit("src/main/Rule.java", "0".repeat(64), "new");
        assertThatThrownBy(() -> files.writeAll(List.of(added, stale))).hasMessageContaining("SHA-256");
        assertThat(root.resolve(added.path())).doesNotExist();
        var known = files.read("src/main/Rule.java", 1, 1);
        var changes = files.writeAll(List.of(added, new LocalRepositoryFiles.Edit(known.path(), known.sha256(), "new")));
        assertThat(changes).hasSize(2);
        assertThat(Files.readString(source)).isEqualTo("new");
        files.write(added.path(), changes.getFirst().sha256(), "refined");
        assertThat(Files.readString(root.resolve(added.path()))).isEqualTo("refined");
    }

    @Test
    void replacesOnlyUniqueOriginalTextAndPreservesWindowsLineEndings() throws Exception {
        var root = temporary.toRealPath();
        String path = "src/main/Rule.java";
        var file = Files.createDirectories(root.resolve("src/main")).resolve("Rule.java");
        Files.writeString(file, "class Rule {\r\n    int a = 1;\r\n    int b = 1;\r\n}\r\n");
        var files = new LocalRepositoryFiles(root, List.of("src/main/"));
        var json = new ObjectMapper();
        var tools = new LocalAgentTools(json, files, () -> Map.of());
        var old = files.read(path, 1, 10);
        var ambiguous = Map.of("path", path, "expectedSha256", old.sha256(), "oldText", "1;", "content", "2;");
        assertThat(tools.call(new PlannedToolCall("ambiguous", "write_file", json.writeValueAsString(ambiguous)), true)
                .ok()).isFalse();
        assertThat(LocalWorkspaces.sha(Files.readAllBytes(file))).isEqualTo(old.sha256());

        var args = Map.of("path", path, "expectedSha256", old.sha256(),
                "oldText", "    int a = 1;\n    int b = 1;", "content", "    int a = 2;\n    int b = 1;");
        var changed = tools.call(new PlannedToolCall("matching", "write_files",
                json.writeValueAsString(Map.of("edits", List.of(args)))), true);
        assertThat(changed.ok()).isTrue();
        assertThat(Files.readString(file)).isEqualTo("class Rule {\r\n    int a = 2;\r\n    int b = 1;\r\n}\r\n");
        assertThat(tools.call(new PlannedToolCall("stale", "write_file", json.writeValueAsString(args)), true)
                .error()).contains("SHA-256");
    }

    @Test
    void readsMultiplePathRangesWithByteAccurateHashesDuringAnalysis() throws Exception {
        var root = temporary.toRealPath();
        var folder = Files.createDirectories(root.resolve("src/main"));
        Path first = Files.writeString(folder.resolve("One.java"), "line 1\r\nline 2\r\n");
        Path second = Files.writeString(folder.resolve("Two.java"), "line 3\n");
        var tools = new LocalAgentTools(new ObjectMapper(), new LocalRepositoryFiles(root, List.of()), () -> Map.of());

        var result = tools.call(new PlannedToolCall("read-many", "read_files", """
                {"files":[{"path":"src/main/One.java","fromLine":2,"toLine":2},{"path":"src/main/Two.java"}]}
                """), false);
        assertThat(result.ok()).isTrue();
        assertThat(result.result()).isEqualTo(List.of(
                new LocalRepositoryFiles.Excerpt("src/main/One.java", LocalWorkspaces.sha(Files.readAllBytes(first)),
                        2, 2, 2, "line 2", false),
                new LocalRepositoryFiles.Excerpt("src/main/Two.java", LocalWorkspaces.sha(Files.readAllBytes(second)),
                        1, 1, 1, "line 3", false)));
        assertThat(tools.call(new PlannedToolCall("empty-batch", "read_files", "{\"files\":[]}"), false).ok()).isFalse();
    }

    @Test
    void toolsCannotRequestWritesInTheReadOnlyPhaseOrSupplyRawMavenCommands() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        var json = new ObjectMapper();
        var tools = new LocalAgentTools(json, new LocalRepositoryFiles(workspace, List.of("src/main/")),
                () -> Map.of("called", true));
        var write = new PlannedToolCall("call-1", "write_file", """
                {"path":"src/main/java/Rule.java","expectedSha256":"","content":"class Rule {}"}
                """);
        assertThat(tools.call(write, false).ok()).isFalse();
        assertThat(Files.exists(workspace.resolve("src"))).isFalse();
        var extra = new PlannedToolCall("call-2", "run_maven_tests", "{\"command\":[\"package\"]}");
        assertThat(tools.call(extra, true).ok()).isFalse();
        assertThat(tools.call(new PlannedToolCall("call-3", "run_maven_tests", "{}"), true).result())
                .isEqualTo(Map.of("called", true));
    }

    @Test
    void rejectsContainerPathsAndStopsEquivalentRetriesBeforeTheReadBudgetIsSpent() throws Exception {
        var root = temporary.toRealPath();
        Files.createDirectory(root.resolve("src"));
        Files.writeString(root.resolve("src/meter.c"), "int main(void){return 0;}");
        Files.writeString(root.resolve("CMakeLists.txt"), "project(meter)");
        var files = new LocalRepositoryFiles(root, List.of("src/meter.c"), LocalToolchain.CMAKE);
        var json = new ObjectMapper();
        var tools = new LocalAgentTools(json, files, () -> null, LocalToolchain.CMAKE);
        var errors = new java.util.ArrayList<LocalAgentTools.Output>();
        int n = 0;
        for (String filter : List.of("", "src", "meter", ".", "", "")) {
            var args = new java.util.HashMap<String, String>();
            args.put("directory", n == 5 ? "/" : "/project");
            if (!filter.isEmpty()) args.put("pathContains", filter);
            var result = tools.call(new PlannedToolCall("bad" + n++, "list_files", json.writeValueAsString(args)), false);
            assertThat(result.ok()).isFalse();
            assertThat(result.error()).contains("相对路径", "根目录用 .");
            errors.add(result);
        }
        var retries = new LocalCodingAgent.PathRetries();
        retries.observe(errors.getFirst());
        assertThatThrownBy(() -> retries.observe(errors.get(1))).isInstanceOf(LocalCodingAgent.Halt.class);
        for (String path : List.of("/project/src/meter.c", "../meter.c", "D:/meter.c", "\\\\host\\file.c")) {
            assertThatThrownBy(() -> files.read(path, 1, 5)).isInstanceOf(IllegalArgumentException.class);
        }
        var corrected = new LocalCodingAgent.PathRetries();
        corrected.observe(errors.getFirst());
        var ok = tools.call(new PlannedToolCall("ok", "list_files", "{\"directory\":\".\"}"), false);
        assertThat(ok.ok()).isTrue();
        corrected.observe(ok);
        corrected.observe(errors.getLast());
        assertThat(tools.call(new PlannedToolCall("read", "read_files",
                "{\"files\":[{\"path\":\"CMakeLists.txt\"},{\"path\":\"src/meter.c\"}]}"), false).ok()).isTrue();
    }
}
