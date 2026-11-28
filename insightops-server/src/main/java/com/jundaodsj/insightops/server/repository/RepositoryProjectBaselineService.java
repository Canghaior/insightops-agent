package com.jundaodsj.insightops.server.repository;

import com.jundaodsj.insightops.businesssystem.application.BusinessSystemStore.Background;
import com.jundaodsj.insightops.businesssystem.application.MavenPomFacts;
import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.BaselineLink;
import com.jundaodsj.insightops.server.businesssystem.BusinessSystemService;
import com.jundaodsj.insightops.server.businesssystem.EngineeringBaselineService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class RepositoryProjectBaselineService {
    private final RepositoryProjectStore projects;
    private final RepositoryImportStore imports;
    private final BusinessSystemService systems;
    private final EngineeringBaselineService baselines;

    public RepositoryProjectBaselineService(RepositoryProjectStore projects, RepositoryImportStore imports,
                                             BusinessSystemService systems, EngineeringBaselineService baselines) {
        this.projects = projects;
        this.imports = imports;
        this.systems = systems;
        this.baselines = baselines;
    }

    @Transactional
    public BaselineLink capture(ActorContext actor, UUID id, Capture request) {
        if (request.requestId() == null || request.sourceVersion() < 1) {
            throw invalid("请提供正在使用的源码版本和保存请求标识。");
        }
        if (!projects.lock(actor, id)) throw missing();
        var project = projects.find(actor, id).orElseThrow(RepositoryProjectBaselineService::missing);
        if (project.version() != request.sourceVersion()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "项目源码已更新，请重新核对运行基线。");
        }
        var source = imports.lock(actor, project.importId()).orElseThrow(RepositoryProjectBaselineService::missing);
        String pom = imports.files(source).stream().filter(file -> "pom.xml".equals(file.path()))
                .map(RepositoryImportStore.FileHeader::mavenPom).filter(java.util.Objects::nonNull)
                .findFirst().orElseThrow(() -> invalid("这一版源码缺少可打包的根 pom.xml。"));
        var originals = Map.of(MavenPomFacts.PATH, bytes(pom),
                "evidence/dependency-tree.txt", bytes(request.dependencyTree()),
                "evidence/maven-version.txt", bytes(request.mavenVersion()),
                "evidence/application.log", bytes(request.runtimeEvidence()));
        UUID systemId = projects.latestBaseline(id).map(BaselineLink::systemId)
                .or(() -> projects.decisionSystem(actor, id)).orElseGet(() -> createSystem(actor, project));
        String label = project.name().substring(0, Math.min(115, project.name().length()))
                + " · 源码 v" + project.version() + " · 运行基线";
        byte[] packed = baselines.packageModule(actor, systemId, label,
                request.focusDependencies() == null ? List.of() : request.focusDependencies(), originals);
        var draft = new EngineeringBaselineService.Draft("module.zip", packed, label,
                "来自已保存的源码项目 " + id + " v" + project.version() + "，原件包含根 POM 和本次运行取证。", "");
        var preview = baselines.preview(actor, systemId, draft);
        var saved = baselines.save(actor, systemId, request.requestId(), preview.token(), draft).baseline();
        BaselineLink link = new BaselineLink(systemId, saved.id(), saved.savedAt());
        projects.linkBaseline(project, link);
        return link;
    }

    @Transactional
    public UUID decisionSystem(ActorContext actor, UUID id) {
        if (!projects.lock(actor, id)) throw missing();
        var project = projects.find(actor, id).orElseThrow(RepositoryProjectBaselineService::missing);
        return projects.decisionSystem(actor, id).orElseGet(() -> {
            UUID systemId = projects.latestBaseline(id).map(BaselineLink::systemId).orElseGet(() -> createSystem(actor, project));
            projects.linkDecisionSystem(actor, id, systemId);
            return systemId;
        });
    }

    private UUID createSystem(ActorContext actor, RepositoryProjectStore.Project project) {
        return systems.create(actor, new BusinessSystemService.Draft(
                new Background(project.name().substring(0, Math.min(120, project.name().length())),
                        "使用项目材料评估升级或业务改造。", "", "", "",
                        "在隔离环境核对构建结果和关键流程。"), List.of(), null)).id();
    }

    private static byte[] bytes(String value) {
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
            throw invalid("请提供 Maven 版本、已解析依赖树和运行环境取证。");
        }
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        if (data.length > 1024 * 1024) throw invalid("每份运行基线原件最多 1 MiB。");
        return data;
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该源码项目。");
    }

    public record Capture(UUID requestId, int sourceVersion, String dependencyTree, String mavenVersion,
                          String runtimeEvidence, List<String> focusDependencies) {}
}
