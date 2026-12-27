package com.jundaodsj.insightops.server.api;

import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.server.auth.CurrentAccount;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

/** Outbound desktop clients. Only a display label, a task ID and a closed set of states cross the wire. */
@RestController
@RequestMapping("/api/v1/desktop-executors")
public class DesktopExecutorController {
    private final JdbcClient jdbc;

    public DesktopExecutorController(JdbcClient jdbc) { this.jdbc = jdbc; }

    public record Registration(@NotNull @Pattern(regexp = "[\\p{L}\\p{N}_. -]{1,48}") String label) {}
    public enum Stage { IDLE, CLAIM, BASELINE, PROPOSE, TEST, RETRY, REVIEW, FAILED, RELEASE }
    public record Pulse(UUID version, @NotNull Stage stage) {}
    public record Device(UUID id, String label, boolean online, UUID version, String stage, boolean active) {}

    private static ActorContext owner(HttpServletRequest request) {
        var account = CurrentAccount.account(request);
        if (!"OWNER".equals(account.role()) && !"SYSTEM_ADMIN".equals(account.systemRole())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return account.actor();
    }

    private static <T> ApiResponse<T> response(HttpServletRequest req, T data) {
        return new ApiResponse<>((String) req.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE), data);
    }

    @PostMapping
    @Transactional
    public ApiResponse<UUID> register(@Valid @RequestBody Registration body, HttpServletRequest req) {
        var a = owner(req);
        if (body.label().isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        jdbc.sql("select id from app_user where id=? for update").param(a.userId()).query(UUID.class).single();
        jdbc.sql("""
                delete from desktop_executor where user_id=? and workspace_id=?
                and seen_at < now() - interval '7 days'
                """).params(a.userId(), a.workspaceId()).update();
        UUID id = UUID.randomUUID();
        int changed = jdbc.sql("""
                insert into desktop_executor(id, workspace_id, user_id, label)
                select ?,?,?,? where (select count(*) from desktop_executor where workspace_id=? and user_id=?) < 20
                """).params(id, a.workspaceId(), a.userId(), body.label().strip(), a.workspaceId(), a.userId()).update();
        if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return response(req, id);
    }

    @GetMapping
    public ApiResponse<List<Device>> devices(HttpServletRequest req) {
        var a = owner(req);
        return response(req, jdbc.sql("""
                select d.id, d.label, d.seen_at > now()-interval '90 seconds' as online,
                       e.version_id, e.stage, coalesce(e.lease_until>now(),false) as active
                from desktop_executor d left join desktop_execution e on e.device_id=d.id
                where d.workspace_id=? and d.user_id=? order by d.seen_at desc
                """).params(a.workspaceId(), a.userId()).query((rs, n) -> new Device(
                rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3),
                rs.getObject(4, UUID.class), rs.getString(5), rs.getBoolean(6))).list());
    }

    @PostMapping("/{id}/disconnect")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void disconnect(@PathVariable UUID id, HttpServletRequest req) {
        var a = owner(req);
        jdbc.sql("delete from desktop_executor where id=? and workspace_id=? and user_id=?")
                .params(id, a.workspaceId(), a.userId()).update();
    }

    @Transactional
    @PostMapping("/{id}/pulse")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void pulse(@PathVariable UUID id, @Valid @RequestBody Pulse body, HttpServletRequest req) {
        var a = owner(req);
        int found = jdbc.sql("update desktop_executor set seen_at=now() where id=? and workspace_id=? and user_id=?")
                .params(id, a.workspaceId(), a.userId()).update();
        if (found == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (body.stage() == Stage.IDLE && body.version() == null) return;
        if (body.version() == null || body.stage() == Stage.IDLE) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (body.stage() == Stage.RELEASE) {
            jdbc.sql("delete from desktop_execution where device_id=? and version_id=?").params(id, body.version()).update();
            return;
        }
        if (body.stage() == Stage.CLAIM) {
            jdbc.sql("delete from desktop_execution where device_id=? and lease_until<=now()").param(id).update();
            int changed = jdbc.sql("""
                    insert into desktop_execution(version_id, workspace_id, user_id, device_id, stage, lease_until)
                    select t.id,t.workspace_id,t.author_id,?,'CLAIM',now()+interval '90 seconds'
                    from report_engineering_task_version t
                    where t.id=? and t.workspace_id=? and t.author_id=? and t.fields->>'readiness'='READY'
                    and not exists(select 1 from report_engineering_task_result r where r.task_version_id=t.id)
                    and not exists(select 1 from report_engineering_task_version v where v.previous_version_id=t.id)
                    and not exists(select 1 from desktop_execution e where e.device_id=? and e.version_id<>t.id)
                    on conflict(version_id) do update set device_id=excluded.device_id, stage='CLAIM',
                    lease_until=excluded.lease_until
                    where desktop_execution.lease_until<=now() or desktop_execution.device_id=excluded.device_id
                    """).params(id, body.version(), a.workspaceId(), a.userId(), id).update();
            if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT);
        } else {
            int changed = jdbc.sql("""
                    update desktop_execution e set stage=?, lease_until=now()+interval '90 seconds'
                    where e.version_id=? and e.device_id=? and e.lease_until>now()
                    and not exists(select 1 from report_engineering_task_result r where r.task_version_id=e.version_id)
                    and not exists(select 1 from report_engineering_task_version v where v.previous_version_id=e.version_id)
                    """).params(body.stage().name(), body.version(), id).update();
            if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }
}
