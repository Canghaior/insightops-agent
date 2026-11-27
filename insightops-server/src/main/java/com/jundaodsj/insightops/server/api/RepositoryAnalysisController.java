package com.jundaodsj.insightops.server.api;

import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore.Source;
import com.jundaodsj.insightops.server.auth.CurrentAccount;
import com.jundaodsj.insightops.server.repository.RepositoryAnalysisService;
import com.jundaodsj.insightops.server.repository.RepositorySnapshot;
import com.jundaodsj.insightops.tool.application.registry.AgentToolDefinition.AccessLevel;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/repository-analyses")
public class RepositoryAnalysisController {
    private final RepositoryAnalysisService service;

    public RepositoryAnalysisController(RepositoryAnalysisService service) { this.service = service; }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<RepositoryAnalysisService.LaunchResult> launch(@RequestParam UUID requestId,
            @RequestParam String rootName, @RequestParam(required = false) String focus,
            @RequestParam(required = false) String modelChoice, @RequestPart MultipartFile source,
            HttpServletRequest request) {
        var account = CurrentAccount.account(request);
        boolean admin = "SYSTEM_ADMIN".equals(account.systemRole());
        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        if (source.getSize() > RepositorySnapshot.MAX_COMPRESSED_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "项目压缩包最多 6 MiB。");
        }
        try {
            var data = service.launch(account.actor(), admin, access(admin, account.role()), requestId,
                    new Source(rootName, source.getBytes()), focus, modelChoice, traceId);
            return new ApiResponse<>(traceId, data);
        } catch (IOException | IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    @PostMapping("/imports/{id}")
    public ApiResponse<RepositoryAnalysisService.ImportStatus> begin(@PathVariable UUID id,
            @RequestBody BeginImport body, HttpServletRequest request) {
        var account = CurrentAccount.account(request);
        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        try {
            return new ApiResponse<>(traceId, service.beginImport(account.actor(), id, body.rootName()));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    @PostMapping(value = "/imports/{id}/batches/{number}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<RepositoryAnalysisService.ImportStatus> append(@PathVariable UUID id, @PathVariable int number,
            @RequestPart MultipartFile batch, HttpServletRequest request) {
        var account = CurrentAccount.account(request);
        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        if (batch.getSize() > RepositoryAnalysisService.MAX_BATCH_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "单批项目文件不能超过 2 MiB。");
        }
        try {
            return new ApiResponse<>(traceId, service.appendBatch(account.actor(), id, number, batch.getBytes()));
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法解析项目文件批次。", exception);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    @PostMapping("/imports/{id}/runs")
    public ApiResponse<RepositoryAnalysisService.LaunchResult> finish(@PathVariable UUID id,
            @RequestBody FinishImport body, HttpServletRequest request) {
        var account = CurrentAccount.account(request);
        boolean admin = "SYSTEM_ADMIN".equals(account.systemRole());
        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        try {
            var data = service.finishImport(account.actor(), admin, access(admin, account.role()), id,
                    body.batchCount(), body.focus(), body.modelChoice(), traceId);
            return new ApiResponse<>(traceId, data);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        }
    }

    private static AccessLevel access(boolean admin, String role) {
        return admin ? AccessLevel.SYSTEM_ADMIN : "OWNER".equals(role)
                ? AccessLevel.WORKSPACE_OWNER : AccessLevel.WORKSPACE_MEMBER;
    }

    public record BeginImport(String rootName) {}

    public record FinishImport(int batchCount, String focus, String modelChoice) {}
}
