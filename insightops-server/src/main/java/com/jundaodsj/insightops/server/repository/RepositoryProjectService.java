package com.jundaodsj.insightops.server.repository;

import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore.Import;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.Activity;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.ActivityView;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.Project;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.SavedImport;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.Task;
import com.jundaodsj.insightops.server.repository.RepositoryAnalysisService.ImportStatus;
import com.jundaodsj.insightops.server.repository.RepositoryAnalysisService.LaunchResult;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition.AccessLevel;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@Service
public class RepositoryProjectService {
    private static final int PAGE_SIZE = 30;

    private final RepositoryProjectStore projects;
    private final RepositoryImportStore imports;
    private final RepositoryAnalysisService analysis;

    public RepositoryProjectService(RepositoryProjectStore projects, RepositoryImportStore imports,
                                    RepositoryAnalysisService analysis) {
        this.projects = projects;
        this.imports = imports;
        this.analysis = analysis;
    }

    public List<Project> list(ActorContext actor) {
        return projects.list(actor);
    }

    public List<SavedImport> availableImports(ActorContext actor) {
        return projects.availableImports(actor);
    }

    public ProjectDetail detail(ActorContext actor, UUID projectId, int page) {
        if (page < 0 || page > Integer.MAX_VALUE / PAGE_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务历史页码无效。");
        }
        Project project = requireProject(actor, projectId);
        List<Task> tasks = projects.history(actor, projectId, page * PAGE_SIZE, PAGE_SIZE + 1);
        boolean hasMore = tasks.size() > PAGE_SIZE;
        return new ProjectDetail(project, hasMore ? List.copyOf(tasks.subList(0, PAGE_SIZE)) : tasks, hasMore,
                projects.baseline(project).orElse(null));
    }

    public ActivityPage activity(ActorContext actor, UUID projectId, ActivityView view, int page) {
        if (page < 0 || page > Integer.MAX_VALUE / PAGE_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目记录页码无效。");
        }
        requireProject(actor, projectId);
        List<Activity> rows = projects.activity(actor, projectId, view, page * PAGE_SIZE, PAGE_SIZE + 1);
        boolean hasMore = rows.size() > PAGE_SIZE;
        return new ActivityPage(hasMore ? List.copyOf(rows.subList(0, PAGE_SIZE)) : rows, hasMore);
    }

    public Activity activityEntry(ActorContext actor, UUID projectId, UUID entryId) {
        requireProject(actor, projectId);
        return projects.activityEntry(actor, projectId, entryId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该项目记录。"));
    }

    public record ActivityPage(List<Activity> items, boolean hasMore) {}

    @Transactional
    public Project create(ActorContext actor, UUID importId, String name) {
        Import source = lockImport(actor, importId);
        if (source.projectId() != null) return requireProject(actor, source.projectId());
        if (source.runId() == null || source.fileCount() == 0 || source.pendingPath() != null) {
            throw conflict("请从已经完成导入的整仓分析创建项目。");
        }
        String projectName = name == null || name.isBlank() ? source.rootName() : name.strip();
        if (projectName.length() > 160 || projectName.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 160 字以内的项目名称。");
        }
        UUID projectId = UUID.randomUUID();
        projects.create(actor, projectId, projectName);
        projects.assignVersion(actor, importId, projectId, 1);
        projects.recordRun(projectId, importId, source.runId(), null, null);
        return requireProject(actor, projectId);
    }

    @Transactional
    public ImportStatus beginUpdate(ActorContext actor, UUID projectId, UUID importId, String rootName) {
        requireProject(actor, projectId);
        return analysis.beginSourceImport(actor, importId, rootName, false);
    }

    @Transactional
    public Project publishUpdate(ActorContext actor, UUID projectId, UUID importId, int batchCount, int baseVersion) {
        Project project = lockProject(actor, projectId);
        Import source = lockImport(actor, importId);
        if (projectId.equals(source.projectId()) && source.nextBatch() == batchCount) return project;
        if (source.projectId() != null || source.runId() != null
                || source.nextBatch() != batchCount || source.pendingPath() != null || source.fileCount() == 0) {
            throw conflict("请确认这次源码导入已完整上传，可以保存为新版本。");
        }
        if (project.version() != baseVersion) throw conflict("项目源码已更新，请刷新项目后再选择新版目录。");
        projects.assignVersion(actor, importId, projectId, project.version() + 1);
        return requireProject(actor, projectId);
    }

    @Transactional
    public LaunchResult launch(ActorContext actor, boolean admin, AccessLevel access, UUID projectId,
                               UUID requestId, int version, String focus, String modelChoice, String traceId) {
        if (requestId == null || version < 1 || focus == null || focus.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入项目任务的问题或要求。");
        }
        Project project = lockProject(actor, projectId);
        String question = analysis.question(focus);
        String hash = RepositoryAnalysisService.hash((version + "\n" + (modelChoice == null ? "" : modelChoice)
                + "\n" + question).getBytes(StandardCharsets.UTF_8));
        var previous = projects.findRequest(projectId, requestId);
        if (previous.isPresent()) {
            var receipt = previous.get();
            if (!hash.equals(receipt.requestHash())) throw conflict("任务内容已变化，请重新提交任务。");
            return new LaunchResult(receipt.runId(), true);
        }
        if (project.version() != version) throw conflict("项目源码已更新，请刷新页面并核对源码版本。");
        analysis.requireResearchAvailable();
        UUID runId = analysis.enqueue(actor, admin, access, project.name(), project.fileCount(), question,
                modelChoice, traceId);
        projects.recordRun(projectId, project.importId(), runId, requestId, hash);
        return new LaunchResult(runId, false);
    }

    private Project lockProject(ActorContext actor, UUID id) {
        if (!projects.lock(actor, id)) throw missingProject();
        return requireProject(actor, id);
    }

    private Project requireProject(ActorContext actor, UUID id) {
        return projects.find(actor, id).orElseThrow(RepositoryProjectService::missingProject);
    }

    private Import lockImport(ActorContext actor, UUID id) {
        if (id == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择已导入的源码。");
        return imports.lock(actor, id).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到项目源码导入。"));
    }

    private static ResponseStatusException missingProject() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该源码项目。");
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    public record ProjectDetail(Project project, List<Task> tasks, boolean hasMore,
                                RepositoryProjectStore.BaselineLink baseline) {}
}
