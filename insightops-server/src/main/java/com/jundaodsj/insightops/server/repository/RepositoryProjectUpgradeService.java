package com.jundaodsj.insightops.server.repository;

import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Analysis;
import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Fact;
import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Kind;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.knowledge.application.KnowledgeStore;
import com.jundaodsj.insightops.project.application.UserProjectWatchStore;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore;
import com.jundaodsj.insightops.server.businesssystem.BusinessSystemService;
import com.jundaodsj.insightops.server.businesssystem.EngineeringBaselineService;
import com.jundaodsj.insightops.server.workflow.AgentWorkflowRunService.LaunchResult;
import com.jundaodsj.insightops.server.workflow.ReleaseVersionRange;
import com.jundaodsj.insightops.server.workflow.UpgradeAssessmentService;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition.AccessLevel;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class RepositoryProjectUpgradeService {
    private static final String RUNTIME_LOG = "evidence/application.log";
    private static final Pattern MYSQL_SERVER = Pattern.compile(
            "(?i)^MySQL(?: Server)?\\s+([0-9]+\\.[0-9]+\\.[0-9]+)(?=[\\s（(]|$)");
    private record Supported(String repository, String label, List<String> dependencies) {}
    private static final List<Supported> SUPPORTED = List.of(
            new Supported("spring-projects/spring-framework", "Spring MVC", List.of("org.springframework:spring-webmvc")),
            new Supported("hibernate/hibernate-orm", "Hibernate ORM", List.of("org.hibernate:hibernate-core", "org.hibernate.orm:hibernate-core")),
            new Supported("mysql/mysql-server", "MySQL Server", List.of()),
            new Supported("mysql/mysql-connector-j", "MySQL Connector/J", List.of("mysql:mysql-connector-java", "com.mysql:mysql-connector-j")));

    private final RepositoryProjectStore projects;
    private final EngineeringBaselineService baselines;
    private final BusinessSystemService systems;
    private final UserProjectWatchStore watched;
    private final KnowledgeStore knowledge;
    private final UpgradeAssessmentService upgrade;

    public RepositoryProjectUpgradeService(RepositoryProjectStore projects, EngineeringBaselineService baselines,
                                           BusinessSystemService systems, UserProjectWatchStore watched,
                                           KnowledgeStore knowledge, UpgradeAssessmentService upgrade) {
        this.projects = projects;
        this.baselines = baselines;
        this.systems = systems;
        this.watched = watched;
        this.knowledge = knowledge;
        this.upgrade = upgrade;
    }

    @Transactional(readOnly = true)
    public Profile profile(ActorContext actor, UUID id) {
        var project = projects.find(actor, id).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "找不到该源码项目。"));
        var link = projects.baseline(project).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.CONFLICT, "请先保存当前源码版本的运行基线。"));
        var evidence = baselines.detail(actor, link.systemId(), link.baselineId()).content().evidence();
        var followed = watched.list(actor).stream().filter(UserProjectWatchStore.ProjectWatch::enabled)
                .collect(Collectors.toMap(item -> item.owner() + "/" + item.name(), item -> item));
        var components = new ArrayList<Component>();
        for (Supported item : SUPPORTED) {
            var component = followed.get(item.repository());
            if (component == null) continue;
            Value current = item.dependencies().isEmpty() ? mysqlServer(actor, link, evidence)
                    : fact(evidence, f -> f.kind() == Kind.MAVEN_RESOLUTION && item.dependencies().contains(f.subject()));
            var currentVersion = current == null ? null : version(current.version());
            if (currentVersion == null) continue;
            var targets = knowledge.archiveReleases(actor.workspaceId(), component.id()).stream()
                    .map(KnowledgeStore.ArchiveRelease::version)
                    .filter(tag -> version(tag) != null && version(tag).compareTo(currentVersion) > 0)
                    .distinct().sorted(Comparator.comparing(RepositoryProjectUpgradeService::version)).toList();
            components.add(new Component(component.id(), item.label(), current, targets));
        }
        var system = systems.detail(actor, link.systemId());
        return new Profile(project.name(), project.version(), link.systemId(), link.baselineId(), system.revision(),
                javaVersion(evidence), List.copyOf(components));
    }

    @Transactional
    public LaunchResult launch(ActorContext actor, boolean admin, AccessLevel access, UUID id, Launch body, String trace) {
        if (body.requestId() == null || body.componentId() == null)
            throw new IllegalArgumentException("请确认要评估的组件和目标版本。");
        if (!projects.lock(actor, id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该源码项目。");
        var profile = profile(actor, id);
        if (body.sourceVersion() != profile.sourceVersion() || !profile.baselineId().equals(body.baselineId())
                || body.systemRevision() != profile.systemRevision()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "源码、基线或系统档案已更新，请重新确认版本。");
        }
        var selected = profile.components().stream().filter(item -> item.id().equals(body.componentId())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("运行基线中未识别出所选组件的实际版本。"));
        if (profile.java() == null)
            throw new IllegalArgumentException("未取得 JDK 版本，请在完整表单中核对运行环境。");
        var command = new UpgradeAssessmentService.Command(selected.id(), selected.current().version(),
                body.targetVersion(), profile.java().version(), "", profile.name(),
                List.of("API 与配置变更", "依赖与兼容性", "测试与回滚"), List.of(), List.of(),
                body.requestId(), "java_backend", Map.of(), null, body.modelChoice(), profile.baselineId());
        return upgrade.launch(actor, admin, access, command, profile.systemId(), profile.systemRevision(), trace);
    }

    private Value mysqlServer(ActorContext actor, RepositoryProjectStore.BaselineLink link, Analysis evidence) {
        if (evidence.files().stream().noneMatch(file -> file.path().equals(RUNTIME_LOG))) return null;
        var data = baselines.download(actor, link.systemId(), link.baselineId(), RUNTIME_LOG);
        return mysqlVersion(new String(data.bytes(), StandardCharsets.UTF_8));
    }

    static Value mysqlVersion(String log) {
        var lines = log.split("\\R");
        var matches = new ArrayList<Value>();
        for (int i = 0; i < lines.length; i++) {
            var line = lines[i].strip();
            var matcher = MYSQL_SERVER.matcher(line);
            if (matcher.find() && (line.toUpperCase(Locale.ROOT).contains("SELECT VERSION()")
                    || line.regionMatches(true, 0, "MySQL Server ", 0, "MySQL Server ".length())))
                matches.add(new Value(matcher.group(1), RUNTIME_LOG, i + 1, "数据库运行记录"));
        }
        return unique(matches);
    }

    static Value javaVersion(Analysis evidence) {
        var runtime = evidence.facts().stream().filter(f -> f.kind() == Kind.RUNTIME_OBSERVATION)
                .map(RepositoryProjectUpgradeService::observed).toList();
        return runtime.isEmpty() ? fact(evidence, f -> f.kind() == Kind.BUILD_ENVIRONMENT) : unique(runtime);
    }

    private static Value fact(Analysis evidence, Predicate<Fact> filter) {
        return unique(evidence.facts().stream().filter(filter).map(RepositoryProjectUpgradeService::observed).toList());
    }

    private static Value unique(List<Value> matches) {
        return matches.stream().map(Value::version).distinct().limit(2).count() == 1 ? matches.getFirst() : null;
    }

    private static Value observed(Fact fact) {
        String kind = switch (fact.kind()) {
            case MAVEN_RESOLUTION -> "Maven 实际解析";
            case RUNTIME_OBSERVATION -> "应用启动记录";
            default -> "Maven 运行环境";
        };
        return new Value(fact.value(), fact.source().path(), fact.source().line(), kind);
    }

    private static ReleaseVersionRange.Version version(String value) {
        try { return ReleaseVersionRange.parse(value); }
        catch (IllegalArgumentException unsupported) { return null; }
    }

    public record Value(String version, String path, int line, String evidence) {}
    public record Component(UUID id, String label, Value current, List<String> targets) {}
    public record Profile(String name, int sourceVersion, UUID systemId, UUID baselineId, int systemRevision,
                          Value java, List<Component> components) {}
    public record Launch(UUID requestId, int sourceVersion, UUID baselineId, int systemRevision,
                         UUID componentId, String targetVersion, String modelChoice) {}
}
