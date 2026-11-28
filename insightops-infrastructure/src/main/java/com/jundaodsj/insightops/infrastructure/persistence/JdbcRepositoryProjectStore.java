package com.jundaodsj.insightops.infrastructure.persistence;

import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.repository.application.RepositoryProjectStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcRepositoryProjectStore implements RepositoryProjectStore {
    private static final String OWNED = "p.workspace_id=:workspace and p.owner_user_id=:owner";
    private static final String PROJECT_SOURCE = """
            select p.id,p.name,i.id as import_id,i.root_name,i.project_version,i.file_count,i.updated_at
            from repository_project p
            cross join lateral (
                select id,root_name,project_version,file_count,updated_at
                from repository_import where project_id=p.id order by project_version desc limit 1
            ) i
            where
            """;
    private static final String PROJECT_ACTIVITY = """
            with project_runs as (
                select r.id as run_id, 'QUESTION' as kind, left(r.question,240) as title, r.status,
                    i.project_version as source_version, null::text as current_version, null::text as target_version,
                    r.created_at, false as can_verify
                from repository_project_run t
                join repository_import i on i.id=t.import_id and i.project_id=t.project_id
                join agent_run r on r.id=t.run_id
                where t.project_id=:project and i.workspace_id=:workspace and i.owner_user_id=:owner
                    and r.workspace_id=:workspace and r.owner_user_id=:owner
                union all
                select r.id, case when w.input_snapshot->>'assessmentType'='SYSTEM_DECISION' then 'DECISION' else 'UPGRADE' end,
                    left(coalesce(w.input_snapshot->>'decisionQuestion',w.input_snapshot->>'projectName',r.question),240), r.status,
                    source.project_version, w.input_snapshot->>'currentVersion', w.input_snapshot->>'targetVersion',
                    r.created_at, w.input_snapshot #>> '{engineeringBaseline,baseline,id}' is not null
                        or w.input_snapshot->>'assessmentType'='SYSTEM_DECISION' and p.decision_system_id=w.business_system_id
                from agent_workflow_run w
                join agent_run r on r.id=w.run_id and r.workspace_id=w.workspace_id and r.owner_user_id=w.owner_user_id
                join repository_project p on p.id=:project and p.workspace_id=:workspace and p.owner_user_id=:owner
                left join lateral (
                    select i.project_version from repository_project_baseline b
                    join repository_import i on i.id=b.import_id and i.project_id=b.project_id
                    where b.project_id=:project and b.system_id=w.business_system_id
                        and b.baseline_id::text=w.input_snapshot #>> '{engineeringBaseline,baseline,id}'
                    order by b.captured_at desc limit 1
                ) source on true
                where w.workspace_id=:workspace and w.owner_user_id=:owner
                    and (p.decision_system_id=w.business_system_id
                        or exists (select 1 from repository_project_baseline b where b.project_id=:project
                            and b.system_id=w.business_system_id))
                    and not exists (select 1 from repository_project_run t where t.project_id=:project and t.run_id=r.id)
            ), research as (
                select p.run_id as id, p.run_id, p.kind, p.title, p.status, p.source_version,
                    p.current_version, p.target_version, p.created_at, r.id as report_id, r.title as report_title,
                    r.id is not null and coalesce(p.can_verify,false) as trial_ready, null::uuid as task_version_id
                from project_runs p left join research_report r on r.source_run_id=p.run_id
                    and r.workspace_id=:workspace and r.user_id=:owner
            ), activity as (
                select * from research
                union all
                select e.id, p.run_id, 'TRIAL', left(t.fields->>'question',240), e.status, p.source_version,
                    p.current_version, p.target_version, e.created_at, p.report_id, p.report_title, true, t.id
                from research p join local_engineering_run e on e.report_id=p.report_id
                join report_engineering_task_version t on t.report_id=e.report_id and t.id=e.task_version_id
                where e.workspace_id=:workspace and e.actor_id=:owner
            )
            select * from activity
            """;
    private final JdbcClient jdbc;

    public JdbcRepositoryProjectStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Project> list(ActorContext actor) {
        return scoped(PROJECT_SOURCE + OWNED + " order by i.updated_at desc, p.id", actor)
                .query(JdbcRepositoryProjectStore::readProject).list();
    }

    @Override
    public Optional<Project> find(ActorContext actor, UUID id) {
        return scoped(PROJECT_SOURCE + OWNED + " and p.id=:id", actor).param("id", id)
                .query(JdbcRepositoryProjectStore::readProject).optional();
    }

    @Override
    public boolean lock(ActorContext actor, UUID id) {
        return scoped("select p.id from repository_project p where " + OWNED + " and p.id=:id for update", actor)
                .param("id", id).query(UUID.class).optional().isPresent();
    }

    @Override
    public List<SavedImport> availableImports(ActorContext actor) {
        return scoped("""
                select id,run_id,root_name,file_count,updated_at from repository_import
                where workspace_id=:workspace and owner_user_id=:owner and project_id is null
                    and run_id is not null and file_count>0
                order by updated_at desc, id limit 100
                """, actor).query((rs, row) -> new SavedImport(rs.getObject("id", UUID.class),
                        rs.getObject("run_id", UUID.class), rs.getString("root_name"), rs.getLong("file_count"),
                        rs.getTimestamp("updated_at").toInstant())).list();
    }

    @Override
    public void create(ActorContext actor, UUID id, String name) {
        scoped("""
                insert into repository_project(id,workspace_id,owner_user_id,name) values(:id,:workspace,:owner,:name)
                """, actor).param("id", id).param("name", name).update();
    }

    @Override
    public void assignVersion(ActorContext actor, UUID importId, UUID projectId, int version) {
        int changed = scoped("""
                update repository_import set project_id=:project, project_version=:version
                where id=:id and workspace_id=:workspace and owner_user_id=:owner and project_id is null
                """, actor).param("project", projectId).param("version", version).param("id", importId).update();
        if (changed != 1) throw new IllegalStateException("The repository import no longer has an assignable version");
    }

    @Override
    public Optional<RunReceipt> findRequest(UUID projectId, UUID requestId) {
        return jdbc.sql("""
                select run_id,request_hash from repository_project_run where project_id=:project and request_id=:request
                """).param("project", projectId).param("request", requestId)
                .query((rs, row) -> new RunReceipt(rs.getObject("run_id", UUID.class), rs.getString("request_hash")))
                .optional();
    }

    @Override
    public void recordRun(UUID projectId, UUID importId, UUID runId, UUID requestId, String requestHash) {
        jdbc.sql("""
                insert into repository_project_run(project_id,import_id,run_id,request_id,request_hash)
                values(:project,:import,:run,:request,:hash)
                """).param("project", projectId).param("import", importId).param("run", runId)
                .param("request", requestId, Types.OTHER).param("hash", requestHash, Types.CHAR).update();
    }

    @Override
    public List<Task> history(ActorContext actor, UUID projectId, int offset, int limit) {
        return scoped("""
                select r.id,r.question,r.status,i.project_version,r.created_at
                from repository_project_run t
                join repository_import i on i.id=t.import_id
                join agent_run r on r.id=t.run_id
                where t.project_id=:project and i.workspace_id=:workspace and i.owner_user_id=:owner
                    and r.workspace_id=:workspace and r.owner_user_id=:owner
                order by r.created_at desc,r.id desc offset :offset limit :limit
                """, actor).param("project", projectId).param("offset", offset).param("limit", limit)
                .query((rs, row) -> new Task(rs.getObject("id", UUID.class), rs.getString("question"),
                        rs.getString("status"), rs.getInt("project_version"), rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    @Override
    public List<Activity> activity(ActorContext actor, UUID projectId, ActivityView view, int offset, int limit) {
        String filter = switch (view) {
            case HISTORY -> "";
            case REPORTS -> " where kind<>'TRIAL' and report_id is not null";
            case TRIAL_REPORTS -> " where kind<>'TRIAL' and trial_ready";
        };
        return scoped(PROJECT_ACTIVITY + filter + " order by created_at desc,id desc offset :offset limit :limit", actor)
                .param("project", projectId).param("offset", offset).param("limit", limit)
                .query(JdbcRepositoryProjectStore::readActivity).list();
    }

    @Override
    public Optional<Activity> activityEntry(ActorContext actor, UUID projectId, UUID entryId) {
        return scoped(PROJECT_ACTIVITY + " where id=:entry", actor).param("project", projectId).param("entry", entryId)
                .query(JdbcRepositoryProjectStore::readActivity).optional();
    }

    private static Activity readActivity(ResultSet rs, int row) throws SQLException {
        return new Activity(rs.getObject("id", UUID.class), rs.getObject("run_id", UUID.class),
                ActivityKind.valueOf(rs.getString("kind")), rs.getString("title"), rs.getString("status"),
                rs.getObject("source_version", Integer.class), rs.getString("current_version"), rs.getString("target_version"),
                rs.getTimestamp("created_at").toInstant(), rs.getObject("report_id", UUID.class),
                rs.getString("report_title"), rs.getBoolean("trial_ready"), rs.getObject("task_version_id", UUID.class));
    }

    @Override
    public Optional<BaselineLink> baseline(Project project) {
        return jdbc.sql("""
                select system_id,baseline_id,captured_at from repository_project_baseline
                where project_id=:project and import_id=:import
                """).param("project", project.id()).param("import", project.importId())
                .query(JdbcRepositoryProjectStore::readBaseline).optional();
    }

    @Override
    public Optional<BaselineLink> latestBaseline(UUID projectId) {
        return jdbc.sql("""
                select system_id,baseline_id,captured_at from repository_project_baseline
                where project_id=:project order by captured_at desc, import_id limit 1
                """).param("project", projectId).query(JdbcRepositoryProjectStore::readBaseline).optional();
    }

    @Override
    public void linkBaseline(Project project, BaselineLink link) {
        jdbc.sql("""
                insert into repository_project_baseline(project_id,import_id,system_id,baseline_id,captured_at)
                values(:project,:import,:system,:baseline,:captured)
                on conflict(import_id) do update set baseline_id=excluded.baseline_id,captured_at=excluded.captured_at
                """).param("project", project.id()).param("import", project.importId())
                .param("system", link.systemId()).param("baseline", link.baselineId())
                .param("captured", java.sql.Timestamp.from(link.capturedAt())).update();
    }

    @Override
    public Optional<UUID> decisionSystem(ActorContext actor, UUID projectId) {
        return scoped("""
                select decision_system_id from repository_project
                where id=:project and workspace_id=:workspace and owner_user_id=:owner and decision_system_id is not null
                """, actor).param("project", projectId).query(UUID.class).optional();
    }

    @Override
    public void linkDecisionSystem(ActorContext actor, UUID projectId, UUID systemId) {
        scoped("""
                update repository_project set decision_system_id=:system
                where id=:project and workspace_id=:workspace and owner_user_id=:owner
                """, actor).param("project", projectId).param("system", systemId).update();
    }

    private static BaselineLink readBaseline(ResultSet rs, int row) throws SQLException {
        return new BaselineLink(rs.getObject("system_id", UUID.class), rs.getObject("baseline_id", UUID.class),
                rs.getTimestamp("captured_at").toInstant());
    }

    private JdbcClient.StatementSpec scoped(String sql, ActorContext actor) {
        return jdbc.sql(sql).param("workspace", actor.workspaceId()).param("owner", actor.userId());
    }

    private static Project readProject(ResultSet rs, int row) throws SQLException {
        return new Project(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getObject("import_id", UUID.class), rs.getString("root_name"), rs.getInt("project_version"),
                rs.getLong("file_count"), rs.getTimestamp("updated_at").toInstant());
    }
}
