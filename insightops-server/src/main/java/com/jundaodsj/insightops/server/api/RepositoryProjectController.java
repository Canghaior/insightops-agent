package com.jundaodsj.insightops.server.api;

import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.Project;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.Activity;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.ActivityView;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.SavedImport;
import com.jundaodsj.insightops.server.auth.CurrentAccount;
import com.jundaodsj.insightops.server.repository.RepositoryAnalysisService.ImportStatus;
import com.jundaodsj.insightops.server.repository.RepositoryAnalysisService.LaunchResult;
import com.jundaodsj.insightops.server.repository.RepositoryProjectService;
import com.jundaodsj.insightops.server.repository.RepositoryProjectBaselineService;
import com.jundaodsj.insightops.server.repository.RepositoryProjectUpgradeService;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore.BaselineLink;
import com.jundaodsj.insightops.server.repository.RepositoryProjectService.ProjectDetail;
import com.jundaodsj.insightops.server.workflow.AgentWorkflowRunService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/repository-projects")
public class RepositoryProjectController {
    private final RepositoryProjectService service;
    private final RepositoryProjectBaselineService baselines;
    private final RepositoryProjectUpgradeService upgrades;

    public RepositoryProjectController(RepositoryProjectService service, RepositoryProjectBaselineService baselines,
                                       RepositoryProjectUpgradeService upgrades) {
        this.service = service;
        this.baselines = baselines;
        this.upgrades = upgrades;
    }

    @GetMapping
    public ApiResponse<List<Project>> list(HttpServletRequest request) {
        return response(request, service.list(CurrentAccount.account(request).actor()));
    }

    @GetMapping("/imports")
    public ApiResponse<List<SavedImport>> imports(HttpServletRequest request) {
        return response(request, service.availableImports(CurrentAccount.account(request).actor()));
    }

    @PostMapping
    public ApiResponse<Project> create(@RequestBody Create body, HttpServletRequest request) {
        return response(request, service.create(CurrentAccount.account(request).actor(), body.importId(), body.name()));
    }

    @GetMapping("/{id}")
    public ApiResponse<ProjectDetail> detail(@PathVariable UUID id, @RequestParam(defaultValue = "0") int page,
                                             HttpServletRequest request) {
        return response(request, service.detail(CurrentAccount.account(request).actor(), id, page));
    }

    @GetMapping("/{id}/activity")
    public ApiResponse<RepositoryProjectService.ActivityPage> activity(@PathVariable UUID id,
            @RequestParam(defaultValue = "HISTORY") ActivityView view, @RequestParam(defaultValue = "0") int page,
            HttpServletRequest request) {
        return response(request, service.activity(CurrentAccount.actor(request), id, view, page));
    }

    @GetMapping("/{id}/activity/{entryId}")
    public ApiResponse<Activity> activityEntry(@PathVariable UUID id, @PathVariable UUID entryId,
                                               HttpServletRequest request) {
        return response(request, service.activityEntry(CurrentAccount.actor(request), id, entryId));
    }

    @PostMapping("/{id}/imports/{importId}")
    public ApiResponse<ImportStatus> begin(@PathVariable UUID id, @PathVariable UUID importId,
                                           @RequestBody RepositoryAnalysisController.BeginImport body,
                                           HttpServletRequest request) {
        try {
            return response(request, service.beginUpdate(CurrentAccount.account(request).actor(),
                    id, importId, body.rootName()));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    @PostMapping("/{id}/imports/{importId}/publish")
    public ApiResponse<Project> publish(@PathVariable UUID id, @PathVariable UUID importId, @RequestBody Publish body,
                                        HttpServletRequest request) {
        return response(request, service.publishUpdate(CurrentAccount.account(request).actor(),
                id, importId, body.batchCount(), body.baseVersion()));
    }

    @PostMapping("/{id}/upgrade-baseline")
    public ApiResponse<BaselineLink> captureBaseline(@PathVariable UUID id,
            @RequestBody RepositoryProjectBaselineService.Capture body, HttpServletRequest request) {
        try {
            return response(request, baselines.capture(CurrentAccount.account(request).actor(), id, body));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    @GetMapping("/{id}/upgrade-profile")
    public ApiResponse<RepositoryProjectUpgradeService.Profile> upgradeProfile(@PathVariable UUID id,
                                                                              HttpServletRequest request) {
        return response(request, upgrades.profile(CurrentAccount.actor(request), id));
    }

    @PostMapping("/{id}/decision-system")
    public ApiResponse<DecisionSystem> decisionSystem(@PathVariable UUID id, HttpServletRequest request) {
        return response(request, new DecisionSystem(baselines.decisionSystem(CurrentAccount.actor(request), id)));
    }

    @PostMapping("/{id}/upgrade-runs")
    public ApiResponse<AgentWorkflowRunService.LaunchResult> upgrade(@PathVariable UUID id,
            @RequestBody RepositoryProjectUpgradeService.Launch input, HttpServletRequest request) {
        var account = CurrentAccount.account(request);
        boolean admin = "SYSTEM_ADMIN".equals(account.systemRole());
        try {
            return response(request, upgrades.launch(account.actor(), admin,
                    RepositoryAnalysisController.access(admin, account.role()), id, input, trace(request)));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    @PostMapping("/{id}/tasks")
    public ApiResponse<LaunchResult> launch(@PathVariable UUID id, @RequestBody Launch body, HttpServletRequest request) {
        var account = CurrentAccount.account(request);
        boolean admin = "SYSTEM_ADMIN".equals(account.systemRole());
        String trace = trace(request);
        try {
            var data = service.launch(account.actor(), admin, RepositoryAnalysisController.access(admin, account.role()),
                    id, body.requestId(), body.version(), body.focus(), body.modelChoice(), trace);
            return new ApiResponse<>(trace, data);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    private static String trace(HttpServletRequest request) {
        return (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
    }

    private static <T> ApiResponse<T> response(HttpServletRequest request, T data) {
        return new ApiResponse<>(trace(request), data);
    }

    public record Create(UUID importId, String name) {}

    public record DecisionSystem(UUID systemId) {}

    public record Publish(int batchCount, int baseVersion) {}

    public record Launch(UUID requestId, int version, String focus, String modelChoice) {}
}
