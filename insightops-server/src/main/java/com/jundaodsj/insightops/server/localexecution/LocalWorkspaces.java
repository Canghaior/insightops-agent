package com.jundaodsj.insightops.server.localexecution;

import com.jundaodsj.insightops.businesssystem.application.MavenPomFacts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class LocalWorkspaces {
    private static final Logger LOG = LoggerFactory.getLogger(LocalWorkspaces.class);
    static final int MAX_PATCH = 1024 * 1024;
    static final int MAX_ROUND_PATCH = 2 * MAX_PATCH;
    static final int MAX_FILES = 6000;
    static final long MAX_SOURCE_BYTES = 96L * 1024 * 1024;
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(45);
    private static final String WORKSPACE_ID = "[A-Za-z0-9][A-Za-z0-9_.-]{0,79}";
    private static final String REVISION = "[0-9a-f]{40}";

    record Workspace(String id, String revision, List<LocalToolchain> toolchains) {}
    record Branch(String name, String revision, boolean checkedOut) {}
    record TextChange(String path, byte[] before, byte[] after) {}

    private final Path catalog;
    private final UUID legacyWorkspaceId;
    private final Path data;
    private final Path mavenRepository;
    private final Map<String, String> gitEnvironment;

    LocalWorkspaces(LocalExecutionProperties properties) throws IOException {
        catalog = configuredDirectory(properties.workspacesRoot(), false, "仓库登记目录");
        legacyWorkspaceId = properties.legacyWorkspaceId();
        data = configuredDirectory(properties.dataRoot(), true, "运行数据目录");
        mavenRepository = configuredDirectory(properties.mavenRepository(), false, "Maven 缓存目录");
        for (List<Path> pair : List.of(List.of(data, catalog), List.of(mavenRepository, data),
                List.of(mavenRepository, catalog))) {
            if (pair.getFirst().startsWith(pair.getLast()) || pair.getLast().startsWith(pair.getFirst())) {
                throw new IllegalArgumentException("仓库、运行数据和 Maven 缓存须使用独立目录。");
            }
        }
        Files.createDirectories(data.resolve("empty-hooks"));
        var emptyConfig = data.resolve("empty-git-config");
        Files.writeString(emptyConfig, "", StandardCharsets.UTF_8);
        gitEnvironment = Map.of("GIT_CONFIG_NOSYSTEM", "1", "GIT_CONFIG_GLOBAL", emptyConfig.toString(),
                "GIT_TERMINAL_PROMPT", "0", "GIT_OPTIONAL_LOCKS", "0", "GIT_LFS_SKIP_SMUDGE", "1");
    }

    Path data() { return data; }
    Path mavenRepository() { return mavenRepository; }

    Scratch scratch() throws IOException {
        return new Scratch(Files.createTempDirectory(data, "patch-preview-"));
    }

    record Scratch(Path directory) implements AutoCloseable {
        @Override public void close() {
            try {
                if (!directory.toRealPath().equals(directory)) return;
                try (var paths = Files.walk(directory)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toList()) remove(path);
                }
            } catch (IOException e) {
                LOG.warn("Unable to remove temporary patch preview {}", directory.getFileName());
            }
        }

        private static void remove(Path path) throws IOException {
            try {
                Files.deleteIfExists(path);
            } catch (AccessDeniedException e) {
                var dos = Files.getFileAttributeView(path, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (dos == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                        !path.toRealPath().equals(path) || !dos.readAttributes().isReadOnly()) throw e;
                // Git marks loose objects read-only on Windows.
                dos.setReadOnly(false);
                Files.delete(path);
            }
        }
    }

    Path originalDirectory(String value) throws IOException {
        if (value == null || value.isBlank() || value.length() > 1024) {
            throw new IllegalArgumentException("请输入原项目 Git 根目录的本机绝对路径。");
        }
        var root = Path.of(value.strip());
        if (!root.isAbsolute() || !root.equals(root.normalize()) || root.toString().startsWith("\\\\")) {
            throw new IllegalArgumentException("请输入原项目 Git 根目录的本机绝对路径。");
        }
        if (!gitDirectory(root) || !root.toRealPath().equals(root) ||
                !root.resolve(".git").toRealPath().equals(root.resolve(".git")) ||
                !Files.isRegularFile(root.resolve(".git/HEAD"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("请选择原项目的 Git 根目录。目录及其 Git 元数据须位于本机常规路径。");
        }
        for (Path managed : List.of(data, catalog, mavenRepository)) {
            if (root.startsWith(managed) || managed.startsWith(root)) {
                throw new IllegalArgumentException("原项目目录须独立于 InsightOps 的登记仓库、运行数据和缓存。");
            }
        }
        return root.toRealPath();
    }

    List<Workspace> list(UUID tenant) throws IOException {
        List<Workspace> workspaces = new ArrayList<>();
        Path root = catalogFor(tenant);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var dirs = Files.list(root)) {
            for (Path child : dirs.filter(p -> p.getFileName().toString().matches(WORKSPACE_ID))
                    .filter(LocalWorkspaces::gitDirectory).sorted(Comparator.naturalOrder()).limit(16).toList()) {
                try {
                    workspaces.add(check(tenant, child.getFileName().toString(), LocalProcess.ACTIVE));
                } catch (IOException | IllegalArgumentException ignored) {
                    // A broken or temporarily inaccessible checkout is not selectable.
                }
            }
        }
        return List.copyOf(workspaces);
    }

    Workspace check(UUID tenant, String id, BooleanSupplier active) throws IOException {
        var source = registered(tenant, id);
        var revision = git(source, active, 500, "rev-parse", "--verify", "HEAD^{commit}").text().strip();
        if (!revision.matches(REVISION)) throw new IllegalArgumentException("当前登记仓库没有可用的 Git 提交。");
        var manifests = rootManifests(source, revision, active);
        var toolchains = new ArrayList<LocalToolchain>();
        for (var toolchain : LocalToolchain.values()) {
            if (toolchain.manifests().stream().anyMatch(manifests::contains)) toolchains.add(toolchain);
        }
        if (toolchains.isEmpty()) throw new IllegalArgumentException("登记仓库缺少受支持的根目录构建配置。");
        return new Workspace(id, revision, List.copyOf(toolchains));
    }

    private List<String> rootManifests(Path source, String revision, BooleanSupplier active) throws IOException {
        var command = new ArrayList<>(List.of("ls-tree", "-z", revision, "--"));
        for (var toolchain : LocalToolchain.values()) command.addAll(toolchain.manifests());
        var entries = git(source, active, 4000, command.toArray(String[]::new)).text();
        var manifests = new ArrayList<String>();
        for (String entry : entries.split("\\x00")) {
            if (entry.startsWith("100644 blob ") || entry.startsWith("100755 blob ")) {
                manifests.add(entry.substring(entry.indexOf('\t') + 1));
            }
        }
        return manifests;
    }

    LocalToolchainSnapshot freeze(UUID tenant, Workspace workspace, LocalToolchain toolchain, String imageId,
                                  BooleanSupplier active) throws IOException {
        var source = registered(tenant, workspace.id());
        var manifests = rootManifests(source, workspace.revision(), active);
        String selected = toolchain.manifests().stream().filter(manifests::contains).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("指定 Git 提交缺少所选工具链的构建配置。"));
        var content = git(source, active, MAX_PATCH, "cat-file", "blob", workspace.revision() + ":" + selected).bytes();
        return new LocalToolchainSnapshot(selected, sha(content), imageId);
    }

    Path prepareToolchain(Path source, String revision, LocalToolchainSnapshot snapshot, Path runDirectory,
                          BooleanSupplier active) throws IOException {
        var root = checkout(source, revision, runDirectory.resolve("workspace"), active);
        Path manifest = root.resolve(snapshot.manifestPath());
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) || Files.size(manifest) > MAX_PATCH ||
                !sha(Files.readAllBytes(manifest)).equals(snapshot.manifestSha256())) {
            throw new IllegalArgumentException("选定提交的构建配置与冻结的原件不一致。");
        }
        return root;
    }

    Path prepare(UUID tenant, Workspace frozen, String expectedPom, Path runDirectory, BooleanSupplier active) throws IOException {
        return prepare(registered(tenant, frozen.id()), frozen.revision(), expectedPom, runDirectory, active);
    }

    Path prepare(Path source, String revision, String expectedPom, Path runDirectory, BooleanSupplier active) throws IOException {
        var root = checkout(source, revision, runDirectory.resolve("workspace"), active);
        Path pom = root.resolve("pom.xml");
        if (!Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS) || Files.size(pom) > MAX_PATCH) {
            throw new IllegalArgumentException("指定提交缺少受支持的根 pom.xml。");
        }
        byte[] bytes = Files.readAllBytes(pom);
        if (!sha(bytes).equals(expectedPom)) {
            throw new IllegalArgumentException("登记仓库该提交的 pom.xml 与冻结的工程基线字节不一致。");
        }
        verifyPom(bytes);
        return root;
    }

    Path checkout(Path source, String revision, Path destination, BooleanSupplier active) throws IOException {
        var root = Files.createDirectory(destination);
        git(root, active, 16_000, "init", "--quiet");
        git(root, active, 32_000, "-c", "protocol.file.allow=always", "fetch", "--quiet", "--no-tags", "--depth=1",
                "--", source.toUri().toString(), revision);
        checkTree(root, revision, active);
        git(root, active, 32_000, "checkout", "--quiet", "--detach", revision);
        if (!git(root, active, 32_000, "status", "--porcelain", "--untracked-files=all").text().isBlank()) {
            throw new IllegalArgumentException("本机工作副本无法还原为干净的指定提交。");
        }

        return root;
    }

    String replay(Path root, byte[] patch, BooleanSupplier active) throws IOException {
        return applyPatch(root, patch, false, active);
    }

    String applyPatch(Path root, byte[] patch, boolean reverse, BooleanSupplier active) throws IOException {
        if (patch.length == 0) return "HEAD";
        var original = Files.createTempFile(root.getParent(), "previous-", ".patch");
        try {
            Files.write(original, patch);
            var args = new ArrayList<>(List.of("apply", "--index"));
            if (reverse) args.add("--reverse");
            args.addAll(List.of("--", original.toString()));
            git(root, active, 16_000, args.toArray(String[]::new));
            var tree = git(root, active, 500, "write-tree").text().strip();
            checkTree(root, tree, active);
            return tree;
        } finally {
            Files.deleteIfExists(original);
        }
    }

    // diff() already staged the final candidate. Replay only newly added test sources and fixtures.
    List<String> newTestFiles(Path candidate, String start, BooleanSupplier active) throws IOException {
        var names = git(candidate, active, MAX_PATCH, "diff", "--cached", "--diff-filter=A", "--name-only", "-z",
                start, "--", "src/test/").text();
        return names.isEmpty() ? List.of() : List.of(names.split("\0"));
    }

    LocalRepositoryFiles withNewTests(Path candidate, String revision, Path destination,
                                     byte[] inherited, List<String> names, BooleanSupplier active) throws IOException {
        var root = checkout(candidate, revision, destination, active);
        replay(root, inherited, active);
        for (String name : names) {
            var from = candidate.resolve(name).normalize();
            var to = root.resolve(name).normalize();
            if (!name.startsWith("src/test/") || !from.startsWith(candidate) || !to.startsWith(root)
                    || !Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS) || !from.toRealPath().equals(from)) {
                throw new IOException("新增测试原件路径不在候选源码内。");
            }
            Files.createDirectories(to.getParent());
            Files.copy(from, to);
        }
        return new LocalRepositoryFiles(root, List.of());
    }

    static void verifyPom(byte[] bytes) {
        MavenPomFacts.read(bytes, List.of(), new ArrayList<>(), new ArrayList<>());
    }

    byte[] diff(Path root, BooleanSupplier active) throws IOException {
        git(root, active, 14_000, "add", "--all", "--force", "--", ".");
        return stagedDiff(root, "HEAD", MAX_PATCH, active);
    }

    byte[] stagedDiff(Path root, String start, BooleanSupplier active) throws IOException {
        return stagedDiff(root, start, MAX_ROUND_PATCH, active);
    }

    private byte[] stagedDiff(Path root, String start, int limit, BooleanSupplier active) throws IOException {
        return git(root, active, limit, "diff", "--cached", "--no-ext-diff", "--no-textconv", "--no-color",
                "--binary", "--full-index", start, "--", ".").bytes();
    }

    List<String> changedPaths(Path root, String start, BooleanSupplier active) throws IOException {
        var names = git(root, active, MAX_PATCH, "diff", "--cached", "--no-renames", "--name-only", "-z",
                start, "--", ".").text();
        return names.isEmpty() ? List.of() : List.of(names.split("\0"));
    }

    List<TextChange> stagedTextChanges(Path root) throws IOException {
        String raw = git(root, LocalProcess.ACTIVE, MAX_PATCH, "diff", "--cached", "--raw", "--no-renames",
                "--no-abbrev", "-z", "HEAD", "--", ".").text();
        if (raw.isEmpty()) return List.of();
        var fields = raw.split("\0");
        var changes = new ArrayList<TextChange>();
        for (int i = 0; i < fields.length; i += 2) {
            var header = fields[i].split(" ");
            boolean added = header[4].equals("A") && header[1].equals("100644");
            boolean modified = header[4].equals("M") && header[0].equals(":" + header[1]);
            if (!added && !modified) {
                throw new IllegalArgumentException("原目录应用支持修改或新增常规文本文件。");
            }
            String path = LocalRepositoryFiles.editablePath(fields[i + 1]);
            changes.add(new TextChange(path, added ? null : readEditBlob(root, header[2]), readEditBlob(root, header[3])));
        }
        return List.copyOf(changes);
    }

    private byte[] readEditBlob(Path root, String object) throws IOException {
        if (!object.matches(REVISION)) throw new IOException("补丁文件的 Git 对象无效。");
        return git(root, LocalProcess.ACTIVE, LocalRepositoryFiles.MAX_EDIT_BYTES, "cat-file", "blob", object).bytes();
    }

    List<Branch> branches(Path repository) throws IOException {
        var format = "%(refname:strip=2)%00%(objectname)%00%(if)%(worktreepath)%(then)yes%(else)no%(end)";
        var refs = git(repository, LocalProcess.ACTIVE, MAX_PATCH, "for-each-ref",
                "--format=" + format, "refs/heads/").text();
        return refs.lines().map(line -> line.split("\0")).filter(row -> row.length == 3 && row[1].matches(REVISION))
                .map(row -> new Branch(row[0], row[1], row[2].equals("yes"))).toList();
    }

    String tree(Path repository, String commit) throws IOException {
        return git(repository, LocalProcess.ACTIVE, 500, "rev-parse", "--verify", commit + "^{tree}").text().strip();
    }

    byte[] headFile(Path repository, String relativePath, int maxBytes) throws IOException {
        return git(repository, LocalProcess.ACTIVE, maxBytes, "cat-file", "blob", "HEAD:" + relativePath).bytes();
    }

    byte[] commitDiff(Path repository, String before, String after) throws IOException {
        return git(repository, LocalProcess.ACTIVE, MAX_ROUND_PATCH, "diff", "--no-ext-diff", "--no-textconv",
                "--no-color", "--binary", "--full-index", before, after, "--", ".").bytes();
    }

    boolean containsCommit(Path repository, String tip, String commit) throws IOException {
        if (tip.equals(commit)) return true;
        var result = runGit(repository, LocalProcess.ACTIVE, 2_000, "merge-base", "--is-ancestor", commit, tip);
        if (result.ok()) return true;
        if (result.end() == LocalProcess.End.EXITED &&
                (Integer.valueOf(1).equals(result.exitCode())
                        || (Integer.valueOf(128).equals(result.exitCode()) && result.text().contains(commit)))) return false;
        throw new IOException("无法核对本机分支的提交历史。");
    }

    String commit(Path scratch, String tree, String parent, String message) throws IOException {
        return git(scratch, LocalProcess.ACTIVE, 2_000, "-c", "user.name=InsightOps", "-c", "user.email=insightops@localhost",
                "-c", "commit.gpgsign=false", "commit-tree", tree, "-p", parent, "-m", message).text().strip();
    }

    void advance(Path scratch, Path repository, Branch branch, String commit) throws IOException {
        String ref = "refs/heads/" + branch.name();
        // The advertised old ref must match the preview, and the receiver only accepts fast-forwards.
        git(scratch, LocalProcess.ACTIVE, 16_000, "-c", "protocol.file.allow=always",
                "-c", "receive.denyCurrentBranch=refuse", "-c", "receive.denyNonFastForwards=true",
                "-c", "receive.denyDeletes=true", "-c", "receive.autogc=false", "push", "--atomic",
                "--no-verify", "--no-follow-tags", "--recurse-submodules=no", "--signed=false", "--porcelain",
                "--force-with-lease=" + ref + ":" + branch.revision(), "--", repository.toUri().toString(), commit + ":" + ref);
    }

    private void checkTree(Path root, String revision, BooleanSupplier active) throws IOException {
        var tree = git(root, active, 2 * MAX_PATCH, "ls-tree", "-rlz", revision).text();
        long bytes = 0;
        int files = 0;
        for (String entry : tree.split("\0")) {
            if (entry.isEmpty()) continue;
            var header = entry.substring(0, entry.indexOf('\t')).strip().split(" +");
            if (!header[0].equals("100644") && !header[0].equals("100755")) {
                throw new IllegalArgumentException("首版不能在含符号链接或子模块的提交上执行。");
            }
            bytes += Long.parseLong(header[3]);
            if (++files > MAX_FILES || bytes > MAX_SOURCE_BYTES) {
                throw new IllegalArgumentException("指定提交超出本地执行的源码大小上限。");
            }
        }
    }

    private LocalProcess.Result git(Path root, BooleanSupplier active, int max, String... arguments) throws IOException {
        var result = runGit(root, active, max, arguments);
        if (!result.ok()) {
            if (result.truncated()) throw new IOException("Git 树或差异超出本地执行证据上限。");
            var message = result.text().strip();
            throw new IOException("Git 操作未完成（" + result.end() + "）" +
                    (message.isEmpty() ? "。" : "。" + message.substring(0, Math.min(message.length(), 500))));
        }
        return result;
    }

    private LocalProcess.Result runGit(Path root, BooleanSupplier active, int max, String... arguments) throws IOException {
        var command = new ArrayList<>(List.of("git", "--literal-pathspecs", "-c", "core.autocrlf=false", "-c",
                "core.longpaths=true", "-c", "core.hooksPath=" + data.resolve("empty-hooks"), "-c",
                "init.templateDir=" + data.resolve("empty-hooks"), "-c", "protocol.allow=never", "-c",
                "core.protectNTFS=true", "-c", "core.protectHFS=true"));
        command.addAll(List.of(arguments));
        return LocalProcess.run(command, root, GIT_TIMEOUT, max, gitEnvironment, active, null);
    }

    private Path catalogFor(UUID tenant) throws IOException {
        if (tenant == null) throw new IllegalArgumentException("本地仓库需要认证工作区。");
        Path root = tenant.equals(legacyWorkspaceId) ? catalog : catalog.resolve(tenant.toString());
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !root.toRealPath().equals(root)) {
            throw new IOException("工作区登记目录不能通过链接指向其他目录。");
        }
        return root;
    }

    Path registered(UUID tenant, String id) throws IOException {
        Path allowed = catalogFor(tenant);
        if (!validWorkspaceId(id) || !gitDirectory(allowed.resolve(id))) {
            throw new IllegalArgumentException("请选择本机已登记的独立 Git 仓库。");
        }
        var root = allowed.resolve(id);
        if (!root.toRealPath().equals(root) || !root.resolve(".git").toRealPath().equals(root.resolve(".git"))) {
            throw new IllegalArgumentException("登记仓库或其 Git 元数据不能指向其他目录。");
        }
        return root;
    }

    static boolean validWorkspaceId(String id) { return id != null && id.matches(WORKSPACE_ID); }

    private static boolean gitDirectory(Path root) {
        return Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) &&
                Files.isDirectory(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS);
    }

    private static Path configuredDirectory(Path directory, boolean create, String label) throws IOException {
        if (directory == null || !directory.isAbsolute() || directory.toString().contains(",")) {
            throw new IllegalArgumentException(label + "须配置为不含逗号的本机绝对路径。");
        }
        if (create) Files.createDirectories(directory);
        var real = directory.toRealPath();
        if (!Files.isDirectory(real)) throw new IllegalArgumentException(label + "不存在。");
        return real;
    }

    static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
