package com.jundaodsj.insightops.server.repository;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore.Source;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

public final class RepositorySnapshot {
    public static final int MAX_COMPRESSED_BYTES = 6 * 1024 * 1024;
    public static final int MAX_JSON_BYTES = 32 * 1024 * 1024;
    public static final int MAX_FILES = 10_000;
    static final int MAX_PATH = 400;
    static final int MAX_READ_FILES = 12;
    static final int MAX_READ_LINES = 600;
    private static final int MAX_LINE_OUTPUT = 1_800;
    private static final int MAX_READ_CHARACTERS = 32_000;
    private static final int SEARCH_PAGE_SIZE = 32;
    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of(
            ".git", ".gradle", ".hg", ".idea", ".svn", "__pycache__", "node_modules", "target", "build", "dist",
            ".work", ".pytest_cache", ".ruff_cache", ".mypy_cache", ".tox", ".cache", ".next", ".venv", "coverage", ".ds_store");
    private static final Set<String> EXCLUDED_NAMES = Set.of(".npmrc", ".pypirc", ".netrc", "id_rsa", "id_ed25519");
    private static final Pattern KEY_FILE = Pattern.compile(".*\\.(pem|key|p12|pfx|jks|keystore)$");

    private final String rootName;
    private final Map<String, String> files;
    private final List<String> paths;
    private final RepositoryModuleIndex index;
    private final StoredFiles stored;

    private RepositorySnapshot(String rootName, List<String> paths, Map<String, String> files, StoredFiles stored) {
        this.rootName = rootName;
        this.paths = paths;
        this.files = files;
        this.stored = stored;
        this.index = RepositoryModuleIndex.from(paths, files);
    }

    public static RepositorySnapshot open(RepositoryImportStore store, RepositoryImportStore.Import source) {
        var headers = store.files(source).stream().filter(h -> validSourcePath(h.path())).toList();
        var poms = new HashMap<String, String>();
        var paths = headers.stream().map(RepositoryImportStore.FileHeader::path).sorted().toList();
        for (var entry : headers) {
            if (entry.mavenPom() != null) poms.put(entry.path(), entry.mavenPom());
        }
        return new RepositorySnapshot(source.rootName(), paths, poms, new StoredFiles(store, source));
    }

    public static RepositorySnapshot read(ObjectMapper json, Source source) {
        String root = source.rootName();
        byte[] compressed = source.compressedFiles();
        if (!validSegment(root) || root.length() > 160 || compressed.length == 0
                || compressed.length > MAX_COMPRESSED_BYTES) {
            throw new IllegalArgumentException("请选择有效项目目录。压缩包最多 6 MiB。");
        }
        byte[] bytes;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            bytes = gzip.readNBytes(MAX_JSON_BYTES + 1);
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法读取项目快照。请重新选择目录。", exception);
        }
        if (bytes.length > MAX_JSON_BYTES) throw new IllegalArgumentException("项目文本快照最多 32 MiB。");

        var files = new TreeMap<String, String>();
        try (var parser = json.createParser(bytes)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalArgumentException("项目快照需要包含文件清单。");
            }
            JsonToken token;
            while ((token = parser.nextToken()) != JsonToken.END_ARRAY) {
                if (token != JsonToken.START_OBJECT || files.size() >= MAX_FILES) {
                    throw new IllegalArgumentException("文件清单格式无效，或超出 10,000 个文件的上限。");
                }
                var entry = json.readValue(parser, SourceFile.class);
                if (entry.path() != null && ignoredDirectory(entry.path().split("/", -1))) continue;
                if (!validSourcePath(entry.path()) || entry.content() == null
                        || entry.content().codePoints().anyMatch(RepositorySnapshot::isUnsupportedText)
                        || files.putIfAbsent(entry.path(), entry.content()) != null) {
                    throw new IllegalArgumentException("项目快照含有无效、重复或不能纳入的文本文件。");
                }
            }
            if (files.isEmpty() || parser.nextToken() != null) {
                throw new IllegalArgumentException("项目快照需要至少一个有效文本文件。");
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法解析项目文件清单。", exception);
        }
        return new RepositorySnapshot(root, List.copyOf(files.keySet()), Collections.unmodifiableMap(files), null);
    }

    static boolean isUnsupportedText(int codePoint) {
        return unpairedSurrogate(codePoint) || (Character.isISOControl(codePoint) && codePoint != '\n'
                && codePoint != '\r' && codePoint != '\t' && codePoint != '\f');
    }

    private static boolean unpairedSurrogate(int codePoint) {
        return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE;
    }

    private static boolean ignoredDirectory(String[] segments) {
        return Arrays.stream(segments).map(segment -> segment.toLowerCase(Locale.ROOT))
                .anyMatch(EXCLUDED_DIRECTORIES::contains);
    }

    static boolean validSourcePath(String path) {
        if (path == null || path.length() > MAX_PATH) return false;
        var segments = path.split("/", -1);
        if (Arrays.stream(segments).anyMatch(segment -> !validSegment(segment))) return false;
        if (ignoredDirectory(segments)) return false;
        String name = segments[segments.length - 1].toLowerCase(Locale.ROOT);
        return !EXCLUDED_NAMES.contains(name) && !KEY_FILE.matcher(name).matches()
                && !name.endsWith(".env") && (!name.startsWith(".env.") || name.endsWith(".example"));
    }

    static boolean validSegment(String segment) {
        return segment != null && !segment.isBlank() && !segment.equals(".") && !segment.equals("..")
                && !segment.contains("/") && !segment.contains("\\") && !segment.contains(":")
                && segment.codePoints().noneMatch(code -> Character.isISOControl(code) || unpairedSurrogate(code));
    }

    String rootName() { return rootName; }

    int fileCount() { return paths.size(); }

    private static int priority(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return switch (name) {
            case "readme.md", "pyproject.toml", "package.json", "pom.xml", "build.gradle",
                    "requirements.txt", "cmakelists.txt", "go.mod", "cargo.toml" -> path.contains("/") ? 1 : 0;
            case "main.py", "launcher.py", "api.py", "app.py", "main.ts", "main.js", "application.java" -> 2;
            default -> 3;
        };
    }

    Map<String, Object> initialOutline() {
        List<String> samplePaths = new ArrayList<>();
        int characters = 0;
        for (String path : paths.stream().sorted(java.util.Comparator.comparingInt(RepositorySnapshot::priority)).toList()) {
            if (samplePaths.size() == 64 || characters + path.length() > 9_600) break;
            samplePaths.add(path);
            characters += path.length();
        }
        return Map.of("root", rootName, "fileCount", fileCount(), "moduleCount", index.modules().size(),
                "directoriesWithManifests", index.modules().stream().limit(32).map(RepositoryModuleIndex.Module::path).toList(),
                "samplePaths", List.copyOf(samplePaths), "sampleContainsAllPaths", samplePaths.size() == fileCount());
    }

    Map<String, Object> overview(String section, int offset) {
        List<?> items = switch (section) {
            case "modules" -> index.modules();
            case "relationships" -> index.relationships();
            default -> throw new IllegalArgumentException("请选择 modules 或 relationships。");
        };
        return Map.of("root", rootName, "fileCount", fileCount(), "moduleCount", index.modules().size(),
                "relationshipCount", index.relationships().size(), "section", section,
                "page", page(items, offset, 32));
    }

    Page<String> list(String prefix, int offset) {
        return page(paths.stream().filter(path -> under(path, prefix)).toList(), offset, 64);
    }

    SearchPage search(String query, String prefix, int offset) {
        if (query.isBlank() || query.indexOf('\n') != -1 || query.indexOf('\r') != -1) {
            throw new IllegalArgumentException("请输入单行搜索词。");
        }
        if (stored != null) {
            var matches = stored.store().search(stored.source(), query, ".".equals(prefix) ? "" : prefix,
                    offset, SEARCH_PAGE_SIZE + 1);
            var hits = matches.stream().limit(SEARCH_PAGE_SIZE)
                    .map(match -> new SearchHit(match.path(), match.line(), match.text(), match.partialLine())).toList();
            return new SearchPage(hits, matches.size() > SEARCH_PAGE_SIZE ? offset + hits.size() : null);
        }
        Pattern pattern = Pattern.compile(Pattern.quote(query), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        var hits = new ArrayList<SearchHit>();
        int seen = 0;
        for (var entry : files.entrySet()) {
            if (!under(entry.getKey(), prefix)) continue;
            var lines = entry.getValue().lines().iterator();
            for (int number = 1; lines.hasNext(); number++) {
                String line = lines.next();
                var match = pattern.matcher(line);
                if (!match.find() || seen++ < offset) continue;
                if (hits.size() == SEARCH_PAGE_SIZE) return new SearchPage(List.copyOf(hits), offset + hits.size());
                int start = Math.max(0, match.start() - 100);
                int end = Math.min(line.length(), Math.max(start + 360, match.end()));
                hits.add(new SearchHit(entry.getKey(), number, line.substring(start, end),
                        start > 0 || end < line.length()));
            }
        }
        return new SearchPage(List.copyOf(hits), null);
    }

    FileRead readFile(String path, int startLine, int endLine) {
        var files = readFiles(List.of(path), startLine, endLine).files();
        if (files.isEmpty()) throw new IllegalArgumentException("该文件不在本次项目快照。");
        return files.getFirst();
    }

    ReadBatch readFiles(List<String> requested, int startLine, int endLine) {
        if (requested.isEmpty() || requested.size() > MAX_READ_FILES) {
            throw new IllegalArgumentException("每次请选择 1 至 " + MAX_READ_FILES + " 个文件。");
        }
        if (startLine < 1 || endLine < startLine) throw new IllegalArgumentException("结束行不能小于起始行。");
        if (requested.stream().anyMatch(path -> !validSourcePath(path))) {
            throw new IllegalArgumentException("请选择仓库内的相对文件路径。");
        }
        int last = (int) Math.min(endLine, (long) startLine + MAX_READ_LINES / requested.size() - 1);
        var reads = new ArrayList<FileRead>();
        var missing = new ArrayList<MissingFile>();
        for (String path : requested) {
            if (Collections.binarySearch(paths, path) >= 0) {
                reads.add(readFile(path, startLine, last, MAX_READ_CHARACTERS / requested.size()));
            } else {
                int slash = path.lastIndexOf('/');
                String parent = path.substring(0, slash + 1);
                String basename = filenameFamily(path.substring(slash + 1));
                List<String> alternatives = paths.stream().filter(item -> item.startsWith(parent)
                                && !item.substring(parent.length()).contains("/")
                                && filenameFamily(item.substring(parent.length())).equals(basename))
                        .limit(5).toList();
                missing.add(new MissingFile(path, alternatives));
            }
        }
        return new ReadBatch(List.copyOf(reads), List.copyOf(missing));
    }

    private static String filenameFamily(String name) {
        return name.toLowerCase(java.util.Locale.ROOT)
                .replaceFirst("\\.min(?=\\.[a-z0-9]+$)", "")
                .replaceFirst("[-.]v?\\d+(?:[.-]\\d+)*(?=\\.[a-z0-9]+$)", "");
    }

    record ReadBatch(List<FileRead> files, List<MissingFile> missingFiles) {}

    record MissingFile(String path, List<String> suggestedPaths) {}

    private FileRead readFile(String path, int startLine, int endLine, int maxCharacters) {
        if (Collections.binarySearch(paths, path) < 0) throw new IllegalArgumentException("该文件不在本次项目快照。");
        if (stored != null) return readStored(path, startLine, endLine, maxCharacters);
        String text = files.get(path);
        var lines = text.lines().skip(startLine - 1L).iterator();
        var output = new ArrayList<SourceLine>();
        int remaining = maxCharacters;
        int next = startLine;
        while (lines.hasNext() && next <= endLine && remaining > 0) {
            String line = lines.next();
            int length = lineLength(line, remaining);
            output.add(new SourceLine(next++, line.substring(0, length), length < line.length()));
            remaining -= length;
        }
        return new FileRead(path, List.copyOf(output), lines.hasNext() ? next : null);
    }

    private FileRead readStored(String path, int startLine, int endLine, int maxCharacters) {
        var lines = stored.store().read(stored.source(), path, startLine, endLine == Integer.MAX_VALUE ? endLine : endLine + 1);
        var output = new ArrayList<SourceLine>();
        int remaining = maxCharacters;
        for (var line : lines) {
            if (line.number() > endLine || remaining == 0) return new FileRead(path, List.copyOf(output), line.number());
            int length = lineLength(line.text(), remaining);
            output.add(new SourceLine(line.number(), line.text().substring(0, length),
                    line.partialLine() || length < line.text().length()));
            remaining -= length;
        }
        return new FileRead(path, List.copyOf(output), null);
    }

    private static int lineLength(String text, int remaining) {
        int length = Math.min(text.length(), Math.min(MAX_LINE_OUTPUT, remaining));
        return length > 0 && length < text.length() && Character.isHighSurrogate(text.charAt(length - 1))
                ? length - 1 : length;
    }

    private static boolean under(String path, String prefix) {
        return prefix.isEmpty() || ".".equals(prefix) || path.equals(prefix)
                || path.startsWith(prefix.endsWith("/") ? prefix : prefix + "/");
    }

    private static <T> Page<T> page(List<T> items, int offset, int limit) {
        int start = Math.min(items.size(), offset);
        int end = Math.min(items.size(), start + limit);
        return new Page<>(items.subList(start, end), items.size(), end < items.size() ? end : null);
    }

    private record SourceFile(String path, String content) {}

    private record StoredFiles(RepositoryImportStore store, RepositoryImportStore.Import source) {}

    record Page<T>(List<T> items, int total, Integer nextOffset) {}
    record SearchPage(List<SearchHit> hits, Integer nextOffset) {}
    record SearchHit(String path, int line, String text, boolean partialLine) {}
    record SourceLine(int line, String text, boolean partialLine) {}
    record FileRead(String path, List<SourceLine> lines, Integer nextLine) {}
}
