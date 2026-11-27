package com.jundaodsj.insightops.infrastructure.persistence;

import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.repository.application.RepositoryAnalysisStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcRepositoryAnalysisStore implements RepositoryAnalysisStore {
    private final JdbcClient jdbc;

    public JdbcRepositoryAnalysisStore(JdbcClient jdbc) { this.jdbc = jdbc; }

    @Override
    public Optional<Receipt> lockRequest(ActorContext actor, UUID requestId) {
        jdbc.sql("select 1 from (select pg_advisory_xact_lock(hashtextextended(:key, 0))) locked")
                .param("key", "repository-analysis:" + actor.workspaceId() + ":" + actor.userId() + ":" + requestId)
                .query(Integer.class).single();
        return scoped("""
                select run_id, request_hash from repository_analysis
                where workspace_id=:workspace and owner_user_id=:owner and request_id=:request
                """, actor).param("request", requestId)
                .query((rs, i) -> new Receipt(rs.getObject("run_id", UUID.class), rs.getString("request_hash")))
                .optional();
    }

    @Override
    public void save(ActorContext actor, UUID runId, UUID requestId, String requestHash, Source source) {
        int inserted = scoped("""
                insert into repository_analysis (run_id,workspace_id,owner_user_id,request_id,request_hash,root_name,compressed_files)
                select id,workspace_id,owner_user_id,:request,:hash,:root,:files from agent_run
                where id=:run and workspace_id=:workspace and owner_user_id=:owner
                """, actor).param("run", runId).param("request", requestId).param("hash", requestHash)
                .param("root", source.rootName()).param("files", source.compressedFiles()).update();
        if (inserted != 1) throw new IllegalStateException("Repository analysis run is outside its source scope");
    }

    @Override
    public Optional<Source> findSource(ActorContext actor, UUID runId) {
        return scoped("""
                select s.root_name,s.compressed_files from repository_analysis s join agent_run r on r.id=s.run_id
                where s.run_id=:run and s.workspace_id=:workspace and s.owner_user_id=:owner
                    and r.workspace_id=s.workspace_id and r.owner_user_id=s.owner_user_id
                """, actor).param("run", runId)
                .query((rs, i) -> new Source(rs.getString("root_name"), rs.getBytes("compressed_files")))
                .optional();
    }

    @Override
    public Optional<Source> findSourceFromCheckpoint(ActorContext actor, UUID checkpointId) {
        return scoped("""
                with recursive lineage(run_id) as (
                    select run_id from agent_plan_checkpoint
                    where id=:checkpoint and workspace_id=:workspace and user_id=:owner
                    union
                    select c.run_id from agent_plan_checkpoint c join lineage l on l.run_id=c.resumed_run_id
                    where c.workspace_id=:workspace and c.user_id=:owner
                )
                select s.root_name,s.compressed_files from repository_analysis s join lineage l on l.run_id=s.run_id
                where s.workspace_id=:workspace and s.owner_user_id=:owner
                """, actor).param("checkpoint", checkpointId)
                .query((rs, i) -> new Source(rs.getString("root_name"), rs.getBytes("compressed_files")))
                .optional();
    }

    @Override
    public Optional<Source> findInSession(ActorContext actor, UUID sessionId) {
        return scoped("""
                select s.root_name,s.compressed_files from repository_analysis s
                join agent_run r on r.id=s.run_id
                join conversation_session c on c.id=r.session_id
                where c.id=:session and s.workspace_id=:workspace and s.owner_user_id=:owner
                  and r.workspace_id=s.workspace_id and r.owner_user_id=s.owner_user_id
                  and c.workspace_id=s.workspace_id and c.owner_user_id=s.owner_user_id
                order by r.created_at desc, r.id desc limit 1
                """, actor).param("session", sessionId)
                .query((rs, i) -> new Source(rs.getString("root_name"), rs.getBytes("compressed_files")))
                .optional();
    }

    private JdbcClient.StatementSpec scoped(String sql, ActorContext actor) {
        return jdbc.sql(sql).param("workspace", actor.workspaceId()).param("owner", actor.userId());
    }
}
