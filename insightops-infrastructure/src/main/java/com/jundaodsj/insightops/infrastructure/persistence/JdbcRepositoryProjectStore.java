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
