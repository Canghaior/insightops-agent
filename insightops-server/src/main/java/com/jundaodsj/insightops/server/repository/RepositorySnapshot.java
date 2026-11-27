package com.jundaodsj.insightops.server.repository;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore.Source;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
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
    private static final int MAX_LINE_OUTPUT = 900;
    private static final int MAX_READ_CHARACTERS = 4_000;
    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of(
            ".git", ".gradle", ".hg", ".idea", ".svn", "__pycache__", "node_modules", "target", "build", "dist",
            ".next", ".venv", "coverage", ".ds_store");
    private static final Set<String> EXCLUDED_NAMES = Set.of(".npmrc", ".pypirc", ".netrc", "id_rsa", "id_ed25519");
    private static final Pattern KEY_FILE = Pattern.compile(".*\\.(pem|key|p12|pfx|jks|keystore)$");

    private final String rootName;
    private final Map<String, String> files;
    private final RepositoryModuleIndex index;

    private RepositorySnapshot(String rootName, TreeMap<String, String> files) {
        this.rootName = rootName;
        this.files = java.util.Collections.unmodifiableMap(files);
        this.index = RepositoryModuleIndex.from(files);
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
        return new RepositorySnapshot(root, files);
    }

    private static boolean isUnsupportedText(int codePoint) {
        return codePoint == 0 || (Character.isISOControl(codePoint) && codePoint != '\n'
                && codePoint != '\r' && codePoint != '\t' && codePoint != '\f');
    }

    private static boolean validSourcePath(String path) {
        if (path == null || path.length() > MAX_PATH) return false;
        var segments = path.split("/", -1);
        if (Arrays.stream(segments).anyMatch(segment -> !validSegment(segment))) return false;
        if (Arrays.stream(segments).map(segment -> segment.toLowerCase(Locale.ROOT))
                .anyMatch(EXCLUDED_DIRECTORIES::contains)) return false;
        String name = segments[segments.length - 1].toLowerCase(Locale.ROOT);
        return !EXCLUDED_NAMES.contains(name) && !KEY_FILE.matcher(name).matches()
                && !name.endsWith(".env") && (!name.startsWith(".env.") || name.endsWith(".example"));
    }

    private static boolean validSegment(String segment) {
        return segment != null && !segment.isBlank() && !segment.equals(".") && !segment.equals("..")
                && !segment.contains("/") && !segment.contains("\\") && !segment.contains(":")
                && segment.codePoints().noneMatch(Character::isISOControl);
    }

    String rootName() { return rootName; }

    int fileCount() { return files.size(); }

    Map<String, Object> initialOutline() {
        List<String> samplePaths = new ArrayList<>();
        int characters = 0;
        for (String path : files.keySet()) {
            if (samplePaths.size() == 24 || characters + path.length() > 2_400) break;
            samplePaths.add(path);
            characters += path.length();
        }
        return Map.of("root", rootName, "fileCount", fileCount(), "moduleCount", index.modules().size(),
                "directoriesWithManifests", index.modules().stream().limit(16).map(RepositoryModuleIndex.Module::path).toList(),
                "samplePaths", List.copyOf(samplePaths), "sampleContainsAllPaths", samplePaths.size() == files.size());
    }

    Map<String, Object> overview(String section, int offset) {
        List<?> items = switch (section) {
            case "modules" -> index.modules();
            case "relationships" -> index.relationships();
            default -> throw new IllegalArgumentException("请选择 modules 或 relationships。");
        };
        return Map.of("root", rootName, "fileCount", files.size(), "moduleCount", index.modules().size(),
                "relationshipCount", index.relationships().size(), "section", section,
                "page", page(items, offset, "modules".equals(section) ? 12 : 6));
    }

    Page<String> list(String prefix, int offset) {
        return page(files.keySet().stream().filter(path -> under(path, prefix)).toList(), offset, 18);
    }

    SearchPage search(String query, String prefix, int offset) {
        if (query.isBlank() || query.indexOf('\n') != -1 || query.indexOf('\r') != -1) {
            throw new IllegalArgumentException("请输入单行搜索词。");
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
                if (hits.size() == 10) return new SearchPage(List.copyOf(hits), offset + hits.size());
                int start = Math.max(0, match.start() - 100);
                int end = Math.min(line.length(), Math.max(start + 360, match.end()));
                hits.add(new SearchHit(entry.getKey(), number, line.substring(start, end),
                        start > 0 || end < line.length()));
            }
        }
        return new SearchPage(List.copyOf(hits), null);
    }

    FileRead readFile(String path, int startLine, int endLine) {
        return readFile(path, startLine, endLine, MAX_READ_CHARACTERS);
    }

    List<FileRead> readFiles(List<String> paths, int startLine, int endLine) {
        if (paths.isEmpty()) throw new IllegalArgumentException("请选择至少一个文件。");
        if (paths.size() == 1) return List.of(readFile(paths.getFirst(), startLine, endLine));
        if (startLine < 1 || endLine < startLine || endLine - startLine >= 100) {
            throw new IllegalArgumentException("每次读取的行范围最多 100 行。");
        }
        int last = Math.min(endLine, startLine + (100 / paths.size()) - 1);
        return paths.stream().map(path -> readFile(path, startLine, last, MAX_READ_CHARACTERS / paths.size())).toList();
    }

    private FileRead readFile(String path, int startLine, int endLine, int maxCharacters) {
        String text = files.get(path);
        if (text == null) throw new IllegalArgumentException("该文件不在本次项目快照。");
        if (startLine < 1 || endLine < startLine || endLine - startLine >= 100) {
            throw new IllegalArgumentException("每次读取最多 100 行。");
        }
        var lines = text.lines().skip(startLine - 1L).iterator();
        var output = new ArrayList<SourceLine>();
        int remaining = maxCharacters;
        int next = startLine;
        while (lines.hasNext() && next <= endLine && remaining > 0) {
            String line = lines.next();
            int length = Math.min(line.length(), Math.min(MAX_LINE_OUTPUT, remaining));
            output.add(new SourceLine(next++, line.substring(0, length), length < line.length()));
            remaining -= length;
        }
        return new FileRead(path, List.copyOf(output), lines.hasNext() ? next : null);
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

    record Page<T>(List<T> items, int total, Integer nextOffset) {}
    record SearchPage(List<SearchHit> hits, Integer nextOffset) {}
    record SearchHit(String path, int line, String text, boolean partialLine) {}
    record SourceLine(int line, String text, boolean partialLine) {}
    record FileRead(String path, List<SourceLine> lines, Integer nextLine) {}
}
