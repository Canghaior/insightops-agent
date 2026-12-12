package com.jundaodsj.insightops.server.localexecution;

import com.jundaodsj.insightops.server.api.ApiResponse;
import com.jundaodsj.insightops.server.api.TraceIdFilter;
import com.jundaodsj.insightops.server.auth.CurrentAccount;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/reports/{reportId}/tasks/versions/{taskVersionId}/local-execution")
class LocalExecutionController {
    private final ObjectProvider<LocalEngineeringRuns> services;

    LocalExecutionController(ObjectProvider<LocalEngineeringRuns> services) { this.services = services; }

    record WorktreeApplicationRequest(String patchSha256) {}

    @GetMapping
    ApiResponse<LocalEngineeringRuns.Overview> overview(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                        HttpServletRequest request) throws IOException {
        var service = services.getIfAvailable();
        return response(request, service != null && operator(request)
                ? service.overview(CurrentAccount.actor(request), reportId, taskVersionId)
                : LocalEngineeringRuns.Overview.disabled());
    }

    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ApiResponse<LocalRunStore.Run> start(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                       @RequestBody LocalRunStore.Command command, HttpServletRequest request) throws IOException {
        return response(request, require(request).start(CurrentAccount.actor(request), reportId, taskVersionId, command));
    }

    @PostMapping("/runs/{runId}/continue")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ApiResponse<LocalRunStore.Run> continueRun(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                              @PathVariable UUID runId, @RequestBody LocalRunStore.ContinueCommand command,
                                              HttpServletRequest request) throws IOException {
        return response(request, require(request).continueRun(CurrentAccount.actor(request), reportId, taskVersionId, runId, command));
    }

    @GetMapping("/runs/{runId}")
    ApiResponse<LocalRunStore.Detail> detail(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                           @PathVariable UUID runId, HttpServletRequest request) {
        return response(request, require(request).detail(CurrentAccount.actor(request), reportId, taskVersionId, runId));
    }

    @PostMapping("/runs/{runId}/cancel")
    ApiResponse<LocalRunStore.Run> cancel(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                        @PathVariable UUID runId, HttpServletRequest request) {
        return response(request, require(request).cancel(CurrentAccount.actor(request), reportId, taskVersionId, runId));
    }

    @GetMapping("/runs/{runId}/patch")
    ResponseEntity<byte[]> patch(@PathVariable UUID reportId, @PathVariable UUID taskVersionId, @PathVariable UUID runId,
                                 HttpServletRequest request) throws IOException {
        return patchResponse(require(request).patch(CurrentAccount.actor(request), reportId, taskVersionId, runId));
    }

    @GetMapping("/runs/{runId}/round-patch")
    ResponseEntity<byte[]> roundPatch(@PathVariable UUID reportId, @PathVariable UUID taskVersionId, @PathVariable UUID runId,
                                     HttpServletRequest request) throws IOException {
        return patchResponse(require(request).roundPatch(CurrentAccount.actor(request), reportId, taskVersionId, runId));
    }

    private static ResponseEntity<byte[]> patchResponse(byte[] bytes) {
        return ResponseEntity.ok().contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store").header("X-Content-Type-Options", "nosniff").body(bytes);
    }

    @GetMapping("/runs/{runId}/branches")
    ApiResponse<List<LocalWorkspaces.Branch>> branches(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                        @PathVariable UUID runId, @RequestParam String repository,
                                                        HttpServletRequest request) throws IOException {
        return response(request, require(request).branches(CurrentAccount.actor(request), reportId, taskVersionId, runId, repository));
    }

    @GetMapping("/runs/{runId}/applications")
    ApiResponse<List<LocalBranchChanges.Change>> applications(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                                @PathVariable UUID runId, HttpServletRequest request) {
        return response(request, require(request).applications(CurrentAccount.actor(request), reportId, taskVersionId, runId));
    }

    @PostMapping("/runs/{runId}/applications/preview")
    ApiResponse<LocalBranchChanges.Preview> previewApplication(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                               @PathVariable UUID runId, @RequestBody LocalBranchChanges.Selection selection,
                                                               HttpServletRequest request) throws IOException {
        return response(request, require(request).previewApplication(
                CurrentAccount.actor(request), reportId, taskVersionId, runId, selection));
    }

    @PostMapping("/runs/{runId}/applications")
    ApiResponse<LocalBranchChanges.Change> confirmApplication(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                              @PathVariable UUID runId, @RequestBody LocalBranchChanges.Command command,
                                                              HttpServletRequest request) throws IOException {
        return response(request, require(request).confirmApplication(
                CurrentAccount.actor(request), reportId, taskVersionId, runId, command));
    }

    @PostMapping("/runs/{runId}/worktree-application")
    ApiResponse<LocalWorktreeApplication.Receipt> applyToWorktree(@PathVariable UUID reportId,
                                                                 @PathVariable UUID taskVersionId,
                                                                 @PathVariable UUID runId,
                                                                 @RequestBody WorktreeApplicationRequest command,
                                                                 HttpServletRequest request) throws IOException {
        return response(request, require(request).applyToWorktree(
                CurrentAccount.actor(request), reportId, taskVersionId, runId, command.patchSha256()));
    }

    @GetMapping("/runs/{runId}/worktree-target")
    ApiResponse<LocalWorktreeChanges.Settings> worktreeSettings(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                               @PathVariable UUID runId, HttpServletRequest request)
            throws IOException {
        return response(request, require(request).worktreeSettings(
                CurrentAccount.actor(request), reportId, taskVersionId, runId, systemAdmin(request)));
    }

    @PutMapping("/runs/{runId}/worktree-target")
    ApiResponse<LocalWorktreeChanges.Settings> setWorktreeTarget(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                                @PathVariable UUID runId,
                                                                @RequestBody LocalWorktreeChanges.TargetCommand target,
                                                                HttpServletRequest request) throws IOException {
        var service = require(request);
        if (!systemAdmin(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请由 InsightOps 系统管理员关联或更换原项目目录。");
        }
        return response(request, service.setWorktreeTarget(CurrentAccount.actor(request), reportId, taskVersionId, runId, target));
    }

    @PostMapping("/runs/{runId}/worktree-applications/preview")
    ApiResponse<LocalWorktreeChanges.Preview> previewWorktree(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                            @PathVariable UUID runId, HttpServletRequest request) throws IOException {
        return response(request, require(request).previewWorktree(CurrentAccount.actor(request), reportId, taskVersionId, runId));
    }

    @PostMapping("/runs/{runId}/worktree-applications")
    ApiResponse<LocalWorktreeChanges.Receipt> confirmWorktree(@PathVariable UUID reportId, @PathVariable UUID taskVersionId,
                                                            @PathVariable UUID runId,
                                                            @RequestBody LocalWorktreeChanges.Command command,
                                                            HttpServletRequest request) throws IOException {
        return response(request, require(request).confirmWorktree(
                CurrentAccount.actor(request), reportId, taskVersionId, runId, command));
    }

    @GetMapping("/runs/{runId}/evidence.zip")
    ResponseEntity<byte[]> evidence(@PathVariable UUID reportId, @PathVariable UUID taskVersionId, @PathVariable UUID runId,
                                    HttpServletRequest request) throws IOException {
        byte[] bytes = require(request).evidence(CurrentAccount.actor(request), reportId, taskVersionId, runId);
        var disposition = ContentDisposition.attachment().filename("insightops-local-execution-" + runId + ".zip").build();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip")).contentLength(bytes.length)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString()).header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff").body(bytes);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ProblemDetail invalid(IllegalArgumentException cause) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, cause.getMessage());
    }

    @ExceptionHandler(IOException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ProblemDetail unavailable(IOException cause) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                cause instanceof LocalRunArchive.IntegrityException ? cause.getMessage()
                        : "无法读取已登记仓库或本地执行原件。请刷新后重试。");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail rejected(ResponseStatusException cause) {
        return cause.getBody();
    }

    private LocalEngineeringRuns require(HttpServletRequest request) {
        var service = services.getIfAvailable();
        if (service == null || !operator(request)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本地执行入口未启用。");
        return service;
    }

    private static boolean operator(HttpServletRequest request) {
        return "OWNER".equals(CurrentAccount.account(request).role()) || systemAdmin(request);
    }

    private static boolean systemAdmin(HttpServletRequest request) {
        return "SYSTEM_ADMIN".equals(CurrentAccount.account(request).systemRole());
    }

    private static <T> ApiResponse<T> response(HttpServletRequest request, T data) {
        return new ApiResponse<>((String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE), data);
    }
}
