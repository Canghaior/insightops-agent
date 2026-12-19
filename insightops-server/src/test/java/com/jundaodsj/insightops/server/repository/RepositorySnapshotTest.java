package com.jundaodsj.insightops.server.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RepositorySnapshotTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void planningPreviewDescribesOnlyDisplayedLinesAndKeepsTheRealCursor() throws IOException {
        var repo = read(List.of(file("a.java", ("x".repeat(96) + "\n").repeat(130))));
        var read = repo.readFile("a.java", 11, 110);
        Map<String, Object> observation = Map.of("result", Map.of("files", List.of(read)));
        var preview = json.valueToTree(RepositoryAnalysisTools.forModel(observation, true)).at("/result/files/0");
        var full = json.valueToTree(RepositoryAnalysisTools.forModel(observation, false)).at("/result/files/0");
        int last = 10 + (int) preview.path("numberedLines").asText().lines().count();
        assertThat(last).isBetween(11, 109);
        assertThat(preview.path("previewThrough").asInt()).isEqualTo(last);
        assertThat(preview.path("nextLine").asInt()).isEqualTo(111);
        assertThat(full.path("numberedLines").asText().lines().count()).isEqualTo(100);
        assertThat(full.has("previewThrough")).isFalse();
    }

    @Test
    void indexesTheAggregatorAndFindsTheCallAcrossModules() throws IOException {
        String orderCode = "orders/src/main/java/OrderService.java";
        String inventoryCode = "inventory/src/main/java/InventoryService.java";
        var snapshot = read(List.of(
                file("pom.xml", """
                        <project><groupId>demo</groupId><artifactId>shop</artifactId>
                        <modules><module>orders</module><module>inventory</module></modules></project>
                        """),
                file("orders/pom.xml", """
                        <project><parent><groupId>demo</groupId><artifactId>shop</artifactId></parent>
                        <artifactId>orders</artifactId><dependencies>
                        <dependency><groupId>${project.groupId}</groupId><artifactId>inventory</artifactId></dependency>
                        </dependencies></project>
                        """),
                file("inventory/pom.xml", "<project><groupId>demo</groupId><artifactId>inventory</artifactId></project>"),
                file(orderCode, "class OrderService {\r\n  void place() { inventory.reserveStock(); }\r\n}\r\n"),
                file(inventoryCode, "class InventoryService {\n  void reserveStock() {}\n}\n")));

        assertThat(snapshot.overview("modules", 0)).containsEntry("moduleCount", 3);
        assertThat(snapshot.overview("relationships", 0).get("page"))
                .isEqualTo(new RepositorySnapshot.Page<>(List.of(
                        new RepositoryModuleIndex.Relationship("MAVEN_MODULE", ".", "orders", "pom.xml", 2),
                        new RepositoryModuleIndex.Relationship("MAVEN_MODULE", ".", "inventory", "pom.xml", 2),
                        new RepositoryModuleIndex.Relationship("MAVEN_DEPENDENCY", "orders", "inventory", "orders/pom.xml", 3)), 3, null));
        assertThat(snapshot.search("reservestock", "", 0).hits())
                .extracting(RepositorySnapshot.SearchHit::path).containsExactly(inventoryCode, orderCode);
        assertThat(snapshot.search("reserveStock", "orders", 0).hits())
                .singleElement().satisfies(hit -> {
                    assertThat(hit.line()).isEqualTo(2);
                    assertThat(hit.text()).contains("inventory.reserveStock()");
                });
        assertThat(snapshot.readFile(orderCode, 2, 2)).isEqualTo(new RepositorySnapshot.FileRead(orderCode,
                List.of(new RepositorySnapshot.SourceLine(2, "  void place() { inventory.reserveStock(); }", false)), 3));
        assertThat(snapshot.readFiles(List.of(orderCode, inventoryCode), 2, 2).files())
                .extracting(RepositorySnapshot.FileRead::path).containsExactly(orderCode, inventoryCode);
    }

    @Test
    void retainsValidFilesAndSuggestsTheExactVersionedFilename() throws IOException {
        String actual = "plugins/ztree/jquery.ztree.core-3.5.min.js";
        String guessed = "plugins/ztree/jquery.ztree.core.js";
        var snapshot = read(List.of(file("pom.xml", "<project/>"), file(actual, "var ztree = true;")));
        var batch = snapshot.readFiles(List.of("pom.xml", guessed), 1, 14);
        assertThat(batch.files()).extracting(RepositorySnapshot.FileRead::path).containsExactly("pom.xml");
        assertThat(batch.missingFiles()).containsExactly(new RepositorySnapshot.MissingFile(guessed, List.of(actual)));
        assertThat(snapshot.readFiles(List.of(actual), 1, 14).missingFiles()).isEmpty();
    }

    @Test
    void ignoresTemporaryDirectoriesAndPrioritizesActualEntryPoints() throws IOException {
        var source = read(List.of(file(".work/temp/out.py", "sensitive"),
                file("module/.Pytest_cache/a", "sensitive"), file("nested/.ruff_cache/b", "sensitive"),
                file("a.py", "normal"), file("pyproject.toml", "name")));
        assertThat(source.fileCount()).isEqualTo(2);
        assertThat(source.initialOutline().get("samplePaths")).isEqualTo(List.of("pyproject.toml", "a.py"));
        assertThat(source.search("sensitive", "", 0).hits()).isEmpty();
        assertThatThrownBy(() -> source.readFile(".work/temp/out.py", 1, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsPathsOutsideTheSnapshotAndRepeatedEntries() throws IOException {
        for (String path : List.of("../outside", "src/../../outside", ".git", ".env", "a/keys/deploy.pem")) {
            var files = List.of(file(path, "not included"));
            assertThatThrownBy(() -> read(files)).isInstanceOf(IllegalArgumentException.class);
        }
        var duplicate = file("src/Main.java", "class Main {}");
        assertThatThrownBy(() -> read(List.of(duplicate, duplicate))).isInstanceOf(IllegalArgumentException.class);
        var snapshot = read(List.of(duplicate));
        assertThatThrownBy(() -> snapshot.readFile("../../outside", 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(snapshot.search("Main", "sr", 0).hits()).isEmpty();
    }

    @Test
    void readsTheFormerlyRejectedRangeAndPaginatesLongerRequests() throws IOException {
        var snapshot = read(List.of(file("A.java", "line\n".repeat(900)),
                file("B.java", "line\n".repeat(900)), file("C.java", "line\n".repeat(900))));
        var paths = List.of("A.java", "B.java", "C.java");
        assertThat(snapshot.readFiles(paths, 1, 180).files()).allSatisfy(page -> {
            assertThat(page.lines()).hasSize(180);
            assertThat(page.nextLine()).isEqualTo(181);
        });
        assertThat(snapshot.readFiles(paths, 1, Integer.MAX_VALUE).files()).allSatisfy(page -> {
            assertThat(page.lines()).hasSize(200);
            assertThat(page.nextLine()).isEqualTo(201);
        });
        assertThat(snapshot.readFile("A.java", 201, 230).lines().getFirst().line()).isEqualTo(201);
    }

    private RepositorySnapshot read(List<Map<String, String>> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(json.writeValueAsBytes(files));
        }
        return RepositorySnapshot.read(json, new Source("shop", bytes.toByteArray()));
    }

    private static Map<String, String> file(String path, String content) {
        return Map.of("path", path, "content", content);
    }
}
