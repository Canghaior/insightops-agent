package com.jundaodsj.insightops.server.report;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.report.application.BuildEvidence.*;
import com.jundaodsj.insightops.report.application.BuildEvidence.Module;
import com.jundaodsj.insightops.report.application.SurefireEvidenceParser;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Deterministic readers for the optional build artifacts. None of their text is executed or dereferenced. */
final class BuildEvidenceDocuments {
    private static final Pattern EXACT_EXCLUDE = Pattern.compile("![A-Za-z_$][\\w$]*");
    private static final Set<String> MAVEN_LAUNCHERS = Set.of("mvn", "mvnw", "mvn.cmd", "mvnw.cmd", "mvn.bat", "mvnw.bat");
    private static final Set<String> GRADLE_LAUNCHERS = Set.of("gradle", "gradlew", "gradle.bat", "gradlew.bat");
    private static final Pattern GRADLE_FINISH = Pattern.compile("^BUILD (SUCCESSFUL|FAILED) in \\d+(?:ms|[hms])(?: \\d+(?:ms|[hms]))*$");
    private static final Pattern LOG_COUNTS = Pattern.compile(
            "^\\[(?:INFO|WARN|WARNING|ERROR)]\\s+Tests run:\\s*(\\d{1,8}),\\s*Failures:\\s*(\\d{1,8}),\\s*Errors:\\s*(\\d{1,8}),\\s*Skipped:\\s*(\\d{1,8})(?:,\\s*Flakes:\\s*(\\d{1,8}))?\\s*$");
    private static final Pattern ANSI_COLORS = Pattern.compile("\\x1b\\[[;\\d]*m");
    private static final Pattern REACTOR_ROW = Pattern.compile(
            "^\\[INFO]\\s+(.+?)\\s+\\.{3,}\\s+(SUCCESS|FAILURE|SKIPPED)(?:\\s+\\[.*])?\\s*$");
    private static final Pattern REACTOR_PROJECT = Pattern.compile("^\\[INFO]\\s+Building (.+?)\\s+\\S+\\s+\\[\\d+/\\d+]$");
    private static final Pattern SUREFIRE_GOAL = Pattern.compile("^\\[INFO]\\s+--- (?:maven-)?surefire(?:-plugin)?:[^: ]+:test .* ---$");
    private static final Pattern COMPILER_ERROR = Pattern.compile(
            "^\\[ERROR]\\s+(?:.*[\\\\/])?([\\w.$-]+\\.java):\\[(\\d+),\\d+]\\s*(.{0,280})$");
    private static final int MAX_MANIFEST_METHODS = 1000;

    private final ObjectMapper json;
    private final SurefireEvidenceParser xml = new SurefireEvidenceParser();

    BuildEvidenceDocuments(ObjectMapper json) { this.json = json; }

    Batch analyze(Summary header, Metadata metadata, List<Original> originals, List<ModuleDeclaration> declarations,
                  BuildTool buildTool) {
        List<TestCase> cases = new ArrayList<>();
        Map<String, Set<String>> suitesByModule = new HashMap<>();
        Map<String, Set<String>> directoriesByModule = new HashMap<>();
        Map<String, List<TestCase>> casesByModule = new HashMap<>();
        boolean reactor = !declarations.isEmpty();
        boolean gradle = buildTool == BuildTool.GRADLE;
        String toolName = gradle ? "Gradle" : "Maven";
        String logSource = "";
        List<String> warnings = new ArrayList<>();
        BuildRecord command = new BuildRecord(List.of(), null, null, null, null, List.of());
        LogFacts log = new LogFacts(null, null);
        List<ExcludedMethod> methods = List.of();
        for (Original original : originals) {
            EvidenceFile file = original.file();
            if (file.kind().isTestXml()) {
                var suite = xml.parse(file.id(), file.name(), original.content());
                String module = Objects.toString(file.modulePath(), "");
                var suites = suitesByModule.computeIfAbsent(module, ignored -> new HashSet<>());
                var basedirs = directoriesByModule.computeIfAbsent(module, ignored -> new HashSet<>());
                if (!suites.add(suite.name())) throw bad(file.name(), "套件名称重复。请将多模块、分次运行或重复 XML 分开。");
                if (suite.basedir() != null && !suite.basedir().isBlank()) basedirs.add(suite.basedir());
                if (basedirs.size() > 1) throw bad(file.name(), "同一模块的 XML basedir 属于不同目录。请核对文件所属模块。");
                if (cases.size() + suite.cases().size() > SurefireEvidenceParser.MAX_CASES)
                    throw bad(file.name(), "每批最多支持 " + SurefireEvidenceParser.MAX_CASES + " 个 testcase。");
                cases.addAll(suite.cases());
                casesByModule.computeIfAbsent(module, ignored -> new ArrayList<>()).addAll(suite.cases());
            } else {
                try {
                    switch (file.kind()) {
                        case MAVEN_LOG -> {
                            logSource = logText(original.content(), reactor, warnings);
                            log = log(logSource, warnings, reactor);
                        }
                        case GRADLE_LOG -> log = gradleLog(text(original.content()));
                        case COMMAND_RECORD -> command = command(object(original.content()), warnings, buildTool);
                        case EXCLUSION_MANIFEST -> methods = manifest(object(original.content()));
                        default -> throw new IllegalStateException("Unsupported evidence kind");
                    }
                } catch (IllegalArgumentException ex) { throw bad(file.name(), ex.getMessage()); }
            }
        }
        if (!reactor && !gradle && suitesByModule.isEmpty() && log.diagnostic() == null)
            throw new IllegalArgumentException("没有用例 XML 时，请提供包含编译失败位置和最终失败标记的 Maven 日志。");
        List<String> excluded = command.excludedClasses();
        Set<String> observedClasses = new HashSet<>();
        for (TestCase test : cases) {
            observedClasses.add(simple(test.className()));
            observedClasses.add(simple(test.suite()));
        }
        List<String> observedExcluded = excluded.stream().filter(observedClasses::contains).toList();
        if (!observedExcluded.isEmpty()) warnings.add("命令排除类也出现在 XML 中，请核对材料是否属于同一次构建：" + String.join("、", observedExcluded));
        Set<String> documented = new HashSet<>();
        for (ExcludedMethod method : methods) documented.add(simple(method.className()));
        if (!excluded.containsAll(documented)) {
            warnings.add("清单中的类未能全部对应命令明确排除的类，不能据此确定排除方法数。原清单可下载。");
            methods = List.of();
        } else if (!excluded.isEmpty() && methods.isEmpty()) {
            warnings.add("命令明确排除了测试类，尚无列出具体方法的来源清单。排除方法数量未知。");
        } else if (!documented.containsAll(excluded)) {
            warnings.add("清单只覆盖部分排除类，已列出的方法以外仍有未知项。");
        }

        Counts counts = Counts.from(cases);
        if (command.command().isEmpty()) warnings.add("未取得 " + toolName + " 执行命令，测试选择范围未知。");
        if (command.exitCode() == null && metadata.exitCode() == null) warnings.add("未取得退出码，不能由 XML 推出构建成功。");
        if (log.outcome() == null) warnings.add(gradle ? "未取得 Gradle 最终 BUILD SUCCESSFUL / BUILD FAILED 标记。"
                : "未取得 Maven 最终 BUILD SUCCESS / BUILD FAILURE 标记。");
        if (command.exitCode() != null && metadata.exitCode() != null && !command.exitCode().equals(metadata.exitCode()))
            warnings.add("命令记录的退出码与用户填写不一致，请核对原件。");
        for (Integer exit : new Integer[]{command.exitCode(), metadata.exitCode()}) {
            if (exit != null && log.outcome() != null && (exit == 0) != log.outcome().equals("SUCCESS")) {
                warnings.add("退出码与 " + toolName + " 日志的最终构建标记不一致，请核对来源。");
                break;
            }
        }
        if (log.counts() != null && !log.counts().equals(counts)) warnings.add("日志最终测试计数与这一批 XML 不一致，请核对遗漏或混入的材料。");
        if ("SUCCESS".equals(log.outcome()) && counts.failures() + counts.errors() > 0)
            warnings.add("日志报告构建成功，但 XML 有失败或报错；请核对日志与测试配置。");
        if (cases.isEmpty()) warnings.add("已导入的套件没有记录任何 testcase。");
        if (reactor) verifyModuleDirectories(declarations, directoriesByModule, casesByModule, warnings);
        List<Module> modules = modules(declarations, logSource, casesByModule, warnings);
        warnings.add(reactor
                ? "统计仅涵盖按模块提交的 XML。模块路径、项目名和选择范围来自提交者。日志状态按唯一的项目名称对应。"
                : gradle ? "统计仅涵盖已上传的 JUnit XML。请核对它们是否来自同一 Gradle 子项目、同一次测试任务，以及任务是否使用了缓存。"
                : "统计仅涵盖已上传的 XML。文件哈希可核对字节。原件是否均来自同一模块、同一次构建和所填提交，以及材料是否齐全，尚未核实。");
        var summary = new Summary(header.id(), header.systemId(), header.reportId(), header.role(),
                header.label(), header.importedAt(), counts);
        return new Batch(summary, metadata, command, log, methods, originals.stream().map(Original::file).toList(),
                List.copyOf(cases), List.copyOf(warnings), modules, buildTool);
    }

    private JsonNode object(byte[] data) {
        try {
            JsonNode root = json.readTree(text(data));
            if (root == null || !root.isObject()) throw new IllegalArgumentException("应为 UTF-8 JSON 对象。");
            return root;
        } catch (JsonProcessingException ex) { throw new IllegalArgumentException("JSON 格式或深度不受支持。"); }
    }

    private static String text(byte[] data) {
        try {
            return decode(data, StandardCharsets.UTF_8);
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("需要 UTF-8 文本文件。");
        }
    }

    private static String logText(byte[] data, boolean reactor, List<String> warnings) {
        if (!reactor) return text(data);
        try {
            return decode(data, StandardCharsets.UTF_8);
        } catch (CharacterCodingException invalidUtf8) {
            try {
                String value = decode(data, Charset.forName("GB18030"));
                warnings.add("Reactor 日志按 GB18030 解码，已保留原始文件字节。");
                return value;
            } catch (CharacterCodingException invalidChineseEncoding) {
                throw new IllegalArgumentException("Reactor 日志应为 UTF-8 或 GB18030 文本。");
            }
        }
    }

    private static String decode(byte[] data, Charset charset) throws CharacterCodingException {
        String value = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data)).toString();
        if (value.indexOf('\0') >= 0) throw new IllegalArgumentException("包含无法按文本处理的字符。");
        return value.startsWith("\uFEFF") ? value.substring(1) : value;
    }

    private static void verifyModuleDirectories(List<ModuleDeclaration> declared, Map<String, Set<String>> basedirs,
                                                Map<String, List<TestCase>> cases, List<String> warnings) {
        var roots = new HashSet<String>();
        for (var module : declared) {
            if (!cases.containsKey(module.path())) continue;
            var directory = basedirs.getOrDefault(module.path(), Set.of()).stream().findFirst().orElse("");
            var normalized = directory.replace('\\', '/').replaceAll("/+$", "");
            boolean windows = normalized.startsWith("//") || normalized.matches("(?i)^[a-z]:.*");
            if (!windows && !normalized.startsWith("/")) {
                warnings.add("模块 " + module.path() + " 的 XML 缺少绝对 basedir，目录归属按提交声明归档。");
                continue;
            }
            String path = module.path();
            if (windows) {
                normalized = normalized.toLowerCase(Locale.ROOT);
                path = path.toLowerCase(Locale.ROOT);
            }
            if (path.equals(".")) {
                roots.add(normalized);
            } else {
                String suffix = "/" + path;
                if (!normalized.endsWith(suffix))
                    throw new IllegalArgumentException("模块 " + module.path() + " 的 XML 原始 basedir 与所选目录不匹配。");
                roots.add(normalized.substring(0, normalized.length() - suffix.length()));
            }
        }
        if (roots.size() > 1) throw new IllegalArgumentException("多模块 XML 的 basedir 未对应到同一 Reactor 根目录。");
    }

    private static List<Module> modules(List<ModuleDeclaration> declared, String source,
                                         Map<String, List<TestCase>> casesByModule, List<String> warnings) {
        if (declared.isEmpty()) return List.of();
        var observed = reactorSummary(source);
        Map<String, Integer> names = new HashMap<>();
        for (var module : declared) names.merge(module.projectName(), 1, Integer::sum);
        int undeclared = 0;
        for (String project : new java.util.TreeSet<>(observed.states().keySet())) {
            if (names.containsKey(project)) continue;
            if (++undeclared <= 32) {
                String label = project.substring(0, Math.min(180, project.length()));
                warnings.add("Reactor 项目 " + label + " 未在模块清单声明，状态 " + observed.states().get(project)
                        + "。无法核对该项目的 XML 覆盖。");
            }
        }
        if (undeclared > 32) warnings.add("未声明的 Reactor 项目共 " + undeclared + " 个，仅列出前 32 个。");
        var modules = new ArrayList<Module>();
        for (var module : declared) {
            ModuleState state = names.get(module.projectName()) == 1
                    ? observed.states().getOrDefault(module.projectName(), ModuleState.UNKNOWN) : ModuleState.UNKNOWN;
            var cases = casesByModule.get(module.path());
            if (Boolean.FALSE.equals(module.selected())) {
                if (state == ModuleState.UNKNOWN && cases == null) state = ModuleState.NOT_SELECTED;
                else warnings.add("模块 " + module.path() + " 的选择声明与日志或 XML 不一致。");
            }
            if (state == ModuleState.SKIPPED && cases != null) {
                warnings.add("模块 " + module.path() + " 在 Reactor 摘要中跳过，但仍有 XML。请核对原件归属。");
            }
            if (state == ModuleState.UNKNOWN) {
                warnings.add("模块 " + module.path() + " 缺少可唯一对应的 Reactor 状态。");
            }
            boolean matched = state == ModuleState.SUCCESS || state == ModuleState.FAILURE;
            boolean noTests = matched && observed.noTests().contains(module.projectName());
            Counts reported = matched ? observed.totals().get(module.projectName()) : null;
            var result = new Module(module.path(), module.projectName(), module.selected(), state,
                    cases == null ? null : Counts.from(cases), noTests, reported);
            if (result.disagreesWithLog()) {
                String summary = noTests ? "无测试" : describe(reported);
                String xml = cases == null ? "未提供" : describe(result.counts());
                warnings.add("模块 " + module.path() + " 覆盖不一致。Surefire 日志 " + summary + "，XML " + xml
                        + "。请核对同次构建的测试原件，不能将未匹配的失败视为通过。");
            } else if (matched && observed.ambiguous().contains(module.projectName())) {
                warnings.add("模块 " + module.path() + " 存在多份或冲突的 Surefire 总结，无法唯一核对 XML。");
            } else if (matched && cases != null && reported == null && !noTests) {
                warnings.add("模块 " + module.path() + " 缺少可唯一归属的 Surefire 总结，XML 计数未与日志核实。");
            }
            modules.add(result);
        }
        return List.copyOf(modules);
    }

    private static String describe(Counts c) {
        return "%d 项（通过 %d，失败 %d，报错 %d，跳过 %d）"
                .formatted(c.total(), c.passed(), c.failures(), c.errors(), c.skipped());
    }

    private record ReactorSummary(Map<String, ModuleState> states, Set<String> noTests,
                                  Map<String, Counts> totals, Set<String> ambiguous) {}
    private static ReactorSummary reactorSummary(String source) {
        var states = new HashMap<String, ModuleState>();
        var duplicateNames = new HashSet<String>();
        boolean started = false;
        boolean inSummary = false;
        for (String raw : source.lines().toList()) {
            String line = ANSI_COLORS.matcher(raw).replaceAll("").strip();
            if (line.startsWith("[INFO] Reactor Summary")) {
                if (started) throw new IllegalArgumentException("日志含多个 Reactor 摘要，请按次导入。");
                started = true;
                inSummary = true;
            } else if (inSummary) {
                var row = REACTOR_ROW.matcher(line);
                if (row.matches()) {
                    if (states.putIfAbsent(row.group(1), ModuleState.valueOf(row.group(2))) != null)
                        duplicateNames.add(row.group(1));
                } else if (!line.equals("[INFO]") && !line.isEmpty()) {
                    inSummary = false;
                }
            }
        }
        duplicateNames.forEach(states::remove);
        return surefireSummary(states, source);
    }

    private static ReactorSummary surefireSummary(Map<String, ModuleState> states, String source) {
        // Maven serial output identifies the project for a Surefire goal by its preceding Building line.
        if (source.contains("MultiThreadedBuilder")) return new ReactorSummary(states, Set.of(), Map.of(), Set.of());
        var totals = new HashMap<String, Counts>();
        var ambiguous = new HashSet<String>();
        var projects = new HashSet<String>();
        var noTests = new HashSet<String>();
        String project = null;
        boolean surefire = false;
        for (String raw : source.lines().toList()) {
            String line = ANSI_COLORS.matcher(raw).replaceAll("").strip();
            if (line.startsWith("[INFO] Reactor Summary")) break;
            if (line.startsWith("[INFO] Building ")) {
                var building = REACTOR_PROJECT.matcher(line);
                project = building.matches() ? building.group(1) : null;
                if (project != null && !projects.add(project)) ambiguous.add(project);
                surefire = false;
            } else if (line.startsWith("[INFO] --- ")) {
                surefire = SUREFIRE_GOAL.matcher(line).matches();
            } else if (surefire && project != null) {
                if (line.equals("[INFO] No tests to run.")) noTests.add(project);
                var count = LOG_COUNTS.matcher(line);
                if (count.matches() && totals.putIfAbsent(project, parseCounts(count)) != null) ambiguous.add(project);
            }
        }
        noTests.stream().filter(p -> totals.containsKey(p) && totals.get(p).total() > 0).forEach(ambiguous::add);
        ambiguous.forEach(totals::remove);
        noTests.removeAll(ambiguous);
        return new ReactorSummary(states, noTests, totals, ambiguous);
    }

    private static Counts parseCounts(java.util.regex.Matcher count) {
        int n = Integer.parseInt(count.group(1)), f = Integer.parseInt(count.group(2));
        int e = Integer.parseInt(count.group(3)), s = Integer.parseInt(count.group(4));
        if (f + e + s > n) throw new IllegalArgumentException("Maven 日志中的测试总结计数互相矛盾。");
        return new Counts(n - f - e - s, f, e, s);
    }

    private static LogFacts log(String source, List<String> warnings, boolean reactor) {
        Counts summary = null;
        String outcome = null;
        String diagnostic = null;
        int totals = 0, finishes = 0;
        for (Iterator<String> it = source.lines().iterator(); it.hasNext();) {
            String line = cleanLogLine(it.next());
            if (!line.startsWith("[")) continue;
            if (diagnostic == null) {
                var failure = COMPILER_ERROR.matcher(line);
                if (failure.matches()) diagnostic = failure.group(1) + ":" + failure.group(2) + " " + failure.group(3).strip();
            }
            if (!reactor && (line.startsWith("[INFO] Reactor Build Order") || line.startsWith("[INFO] Reactor Summary")))
                throw new IllegalArgumentException("检测到 Maven Reactor 日志，请按模块、按次导入构建材料。");
            var count = LOG_COUNTS.matcher(line);
            if (count.matches()) {
                if (count.group(5) != null && Integer.parseInt(count.group(5)) > 0)
                    throw new IllegalArgumentException("Maven 测试总结报告了 flaky 重跑结果，暂不支持按普通单次测试进行对照。");
                var parsed = parseCounts(count);
                if (!reactor) summary = parsed;
                totals++;
            }
            if (line.equals("[INFO] BUILD SUCCESS") || line.equals("[INFO] BUILD FAILURE")) {
                outcome = line.endsWith("SUCCESS") ? "SUCCESS" : "FAILURE";
                finishes++;
            }
        }
        if (finishes > 1 || (!reactor && totals > 1))
            throw new IllegalArgumentException("日志有多个构建或测试总结，请提供同一次构建的日志。");
        if (summary == null && !reactor) warnings.add("日志中没有识别到整次测试的 Maven 总结行。");
        return new LogFacts(outcome, summary, "FAILURE".equals(outcome) ? diagnostic : null);
    }

    private static LogFacts gradleLog(String source) {
        String outcome = null;
        for (Iterator<String> it = source.lines().iterator(); it.hasNext();) {
            var finish = GRADLE_FINISH.matcher(cleanLogLine(it.next()));
            if (!finish.matches()) continue;
            if (outcome != null) throw new IllegalArgumentException("日志有多个 Gradle 构建总结，请提供单次构建日志。");
            outcome = finish.group(1).equals("SUCCESSFUL") ? "SUCCESS" : "FAILURE";
        }
        return new LogFacts(outcome, null);
    }

    private static String cleanLogLine(String line) {
        return (line.indexOf('\u001b') >= 0 ? ANSI_COLORS.matcher(line).replaceAll("") : line).strip();
    }

    private static BuildRecord command(JsonNode root, List<String> warnings, BuildTool tool) {
        JsonNode args = root.get("command");
        if (args == null && List.of("exit", "exitCode", "start", "startedAt", "end", "endedAt").stream().noneMatch(root::has))
            throw new IllegalArgumentException("未找到支持的命令字段。可使用 command、exit/exitCode、start/startedAt 或 end/endedAt。");
        List<String> command = new ArrayList<>();
        if (args != null && !args.isNull()) {
            if (!args.isArray() || args.size() > 256) throw new IllegalArgumentException("command 应为最多 256 个参数的数组。");
            for (JsonNode arg : args) command.add(string(arg, 4096, "command 参数"));
        }
        Integer exit = optionalExit(root, "exit");
        Integer exitCode = optionalExit(root, "exitCode");
        if (exit != null && exitCode != null && !exit.equals(exitCode))
            throw new IllegalArgumentException("exit 和 exitCode 的值不一致，请核对原始构建记录。");
        if (exit == null) exit = exitCode;
        List<String> selectors = new ArrayList<>();
        boolean otherTestProperty = false;
        for (int i = 0; tool == BuildTool.MAVEN && i < command.size(); i++) {
            String arg = command.get(i);
            if (arg.startsWith("-Dtest=")) selectors.add(arg.substring(7));
            else if (arg.equals("-Dtest") || arg.equals("--define=test") || arg.startsWith("--define=test=")) {
                otherTestProperty = true;
                selectors.add(arg);
            } else if ((arg.equals("-D") || arg.equals("--define")) && i + 1 < command.size()) {
                String next = command.get(i + 1);
                if (next.equals("test") || next.startsWith("test=")) {
                    otherTestProperty = true;
                    selectors.add(arg + " " + next);
                }
            }
        }
        String selector = selectors.isEmpty() ? null : String.join(" | ", selectors);
        List<String> excluded = List.of();
        List<String> tokens = selectors.size() == 1 ? List.of(selector.split(",", -1)) : List.of();
        if (!command.isEmpty() && !isLauncher(command.getFirst(), tool == BuildTool.GRADLE ? GRADLE_LAUNCHERS : MAVEN_LAUNCHERS)) {
            selector = null;
            warnings.add(tool == BuildTool.GRADLE ? "未识别到直接启动 Gradle 的命令。保留原始参数，测试选择范围未知。"
                    : "未识别到直接启动 Maven 的命令。保留原始参数，具体排除范围未知。");
        } else if (tool == BuildTool.GRADLE) {
            selector = gradleSelector(command);
        } else if (!otherTestProperty && !tokens.isEmpty() && tokens.stream().allMatch(x -> EXACT_EXCLUDE.matcher(x).matches())) {
            excluded = tokens.stream().map(x -> x.substring(1)).distinct().toList();
        } else if (!selectors.isEmpty() || otherTestProperty) {
            warnings.add("选择器包含通配、方法、组合、重复或不支持的参数写法，保留原命令，具体排除范围未知。");
        }
        String start = time(root, "start", "startedAt"), end = time(root, "end", "endedAt");
        if (start != null && end != null && OffsetDateTime.parse(start).isAfter(OffsetDateTime.parse(end)))
            warnings.add("命令记录的结束时间早于开始时间，请核对原记录。");
        return new BuildRecord(List.copyOf(command), exit, start, end, selector, excluded);
    }

    private static String gradleSelector(List<String> command) {
        var selectors = new ArrayList<String>();
        for (int i = 1; i < command.size(); i++) {
            String arg = command.get(i);
            if (arg.equals("--tests") && i + 1 < command.size() && !command.get(i + 1).startsWith("-"))
                selectors.add(command.get(++i));
            else if (arg.startsWith("--tests=")) selectors.add(arg.substring("--tests=".length()));
        }
        return selectors.isEmpty() ? null : String.join(" | ", selectors);
    }

    private static boolean isLauncher(String command, Set<String> launchers) {
        // Inspect the recorded name only; the path belongs to the external build environment.
        if (command.contains("://")) return false;
        String path = command.replace('\\', '/');
        return launchers.contains(path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT));
    }

    private static List<ExcludedMethod> manifest(JsonNode root) {
        JsonNode rows = root.get("excludedMethods");
        if (rows == null || !rows.isArray() || rows.size() > MAX_MANIFEST_METHODS)
            throw new IllegalArgumentException("excludedMethods 应为最多 1000 行的方法清单。");
        List<ExcludedMethod> result = new ArrayList<>();
        Set<List<String>> seen = new HashSet<>();
        for (JsonNode row : rows) {
            String clazz = string(row.path("className"), 512, "className");
            String name = string(row.path("methodName"), 512, "methodName");
            String source = string(row.path("source"), 1024, "source");
            if (clazz.isBlank() || name.isBlank() || !source.matches(".+:[1-9][0-9]{0,8}"))
                throw new IllegalArgumentException("排除方法需要类、方法和带行号的来源位置。");
            if (!seen.add(List.of(clazz, name))) throw new IllegalArgumentException("清单中有重复的方法身份。");
            result.add(new ExcludedMethod(clazz, name, source));
        }
        return List.copyOf(result);
    }

    static String timestamp(String value, String field) {
        if (value == null || value.isBlank()) return null;
        try { OffsetDateTime.parse(value); }
        catch (DateTimeParseException ex) { throw new IllegalArgumentException(field + " 需要带时区的 ISO 时间。"); }
        return value;
    }

    private static String time(JsonNode root, String key) {
        return !root.hasNonNull(key) ? null : timestamp(string(root.get(key), 100, key), key);
    }

    private static String time(JsonNode root, String key, String alias) {
        String value = time(root, key);
        String alternate = time(root, alias);
        if (value != null && alternate != null && !OffsetDateTime.parse(value).isEqual(OffsetDateTime.parse(alternate)))
            throw new IllegalArgumentException(key + " 和 " + alias + " 的时间不一致，请核对原始构建记录。");
        return value == null ? alternate : value;
    }

    private static Integer optionalExit(JsonNode root, String key) {
        if (!root.hasNonNull(key)) return null;
        JsonNode value = root.get(key);
        if (!value.isIntegralNumber() || !value.canConvertToInt())
            throw new IllegalArgumentException(key + " 应为整数。");
        return value.intValue();
    }

    private static String string(JsonNode node, int max, String key) {
        if (!node.isTextual() || node.textValue().length() > max || node.textValue().indexOf('\0') >= 0)
            throw new IllegalArgumentException(key + " 应为不超出限制的文本。");
        return node.textValue();
    }

    private static String simple(String className) { return className.substring(className.lastIndexOf('.') + 1); }
    private static IllegalArgumentException bad(String name, String message) { return new IllegalArgumentException(name + "：" + message); }
}
