package com.jundaodsj.insightops.infrastructure.persistence;

import com.jundaodsj.insightops.identity.application.ActorContext;
import com.jundaodsj.insightops.repository.application.RepositoryImportStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcRepositoryImportStore implements RepositoryImportStore {
    private static final String COLUMNS =
            "id,root_name,next_batch,pending_path,next_part,file_count,run_id,launch_hash,project_id";
    private static final String OWNED = "workspace_id=:workspace and owner_user_id=:owner";
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public JdbcRepositoryImportStore(JdbcClient jdbc, JdbcTemplate batches) {
        this.jdbc = jdbc;
        this.batches = batches;
    }

    @Override
    public Optional<Import> begin(ActorContext actor, UUID id, String rootName) {
        scoped("""
                insert into repository_import(id,workspace_id,owner_user_id,root_name)
                values(:id,:workspace,:owner,:root) on conflict (id) do nothing
                """, actor).param("id", id).param("root", rootName).update();
        return lock(actor, id);
    }

    @Override
    public Optional<Import> lock(ActorContext actor, UUID id) {
        return scoped("select " + COLUMNS + " from repository_import where id=:id and " + OWNED + " for update", actor)
                .param("id", id).query(JdbcRepositoryImportStore::readImport).optional();
    }

    @Override
    public Optional<String> batchHash(UUID id, int number) {
        return jdbc.sql("select payload_hash from repository_import_batch where import_id=:id and batch_number=:number")
                .param("id", id).param("number", number).query(String.class).optional();
    }

    @Override
    public void append(Import current, String hash, List<Part> parts, String pendingPath, int nextPart, long completed) {
        UUID id = current.id();
        var whole = parts.stream().filter(part -> part.last() && part.index() == 0).toList();
        var pieces = parts.stream().filter(part -> !part.last() || part.index() != 0).toList();
        batches.batchUpdate("insert into repository_import_file(import_id,path,content) values (?,?,?)",
                whole, whole.size() + 1, (ps, part) -> {
                    ps.setObject(1, id);
                    ps.setString(2, part.path());
                    ps.setString(3, part.content());
                });
        batches.batchUpdate("insert into repository_import_piece(import_id,path,part_index,content) values (?,?,?,?)",
                pieces, pieces.size() + 1, (ps, part) -> {
                    ps.setObject(1, id);
                    ps.setString(2, part.path());
                    ps.setInt(3, part.index());
                    ps.setString(4, part.content());
                });
        List<String> assembled = pieces.stream().filter(Part::last).map(Part::path).toList();
        if (!assembled.isEmpty()) {
            jdbc.sql("""
                    with consumed as (
                        delete from repository_import_piece where import_id=:id and path in (:paths)
                        returning path,part_index,content
                    )
                    insert into repository_import_file(import_id,path,content)
                    select :id,path,string_agg(content,'' order by part_index) from consumed group by path
                    """).param("id", id).param("paths", assembled).update();
        }
        jdbc.sql("insert into repository_import_batch(import_id,batch_number,payload_hash) values(:id,:number,:hash)")
                .param("id", id).param("number", current.nextBatch()).param("hash", hash).update();
        jdbc.sql("""
                update repository_import set next_batch=next_batch+1, pending_path=:path, next_part=:next,
                    file_count=file_count+:completed, updated_at=now() where id=:id
                """).param("id", id).param("path", pendingPath).param("next", nextPart).param("completed", completed).update();
    }

    @Override
    public void finish(Import current, UUID runId, String launchHash) {
        jdbc.sql("update repository_import set run_id=:run, launch_hash=:hash, updated_at=now() where id=:id")
                .param("id", current.id()).param("run", runId).param("hash", launchHash).update();
    }

    @Override
    public void expireBefore(Instant cutoff) {
        jdbc.sql("delete from repository_import where run_id is null and project_id is null and updated_at < :cutoff")
                .param("cutoff", Timestamp.from(cutoff)).update();
    }

    @Override
    public Optional<Import> findForRun(ActorContext actor, UUID runId, UUID checkpointId) {
        var direct = scoped("""
                select %s from repository_import where %s and (
                    run_id=:run or id in (select import_id from repository_project_run where run_id=:run)
                )
                """.formatted(COLUMNS, OWNED), actor)
                .param("run", runId).query(JdbcRepositoryImportStore::readImport).optional();
        if (direct.isPresent() || checkpointId == null) return direct;
        return scoped("""
                with recursive lineage(run_id) as (
                    select run_id from agent_plan_checkpoint where id=:checkpoint and workspace_id=:workspace and user_id=:owner
                    union
                    select c.run_id from agent_plan_checkpoint c join lineage l on l.run_id=c.resumed_run_id
                    where c.workspace_id=:workspace and c.user_id=:owner
                )
                select %s from repository_import where %s and (
                    run_id in (select run_id from lineage)
                    or id in (select import_id from repository_project_run where run_id in (select run_id from lineage))
                )
                """.formatted(COLUMNS, OWNED), actor).param("checkpoint", checkpointId)
                .query(JdbcRepositoryImportStore::readImport).optional();
    }

    @Override
    public Optional<Import> findInSession(ActorContext actor, UUID sessionId) {
        return scoped("""
                with session_runs as (
                    select r.id from agent_run r join conversation_session c on c.id = r.session_id
                    where c.id = :session and c.workspace_id = :workspace and c.owner_user_id = :owner
                      and r.workspace_id = :workspace and r.owner_user_id = :owner
                )
                select %s from repository_import where %s and (
                    run_id in (select id from session_runs)
                    or id in (select import_id from repository_project_run where run_id in (select id from session_runs))
                )
                order by updated_at desc, id desc limit 1
                """.formatted(COLUMNS, OWNED), actor).param("session", sessionId)
                .query(JdbcRepositoryImportStore::readImport).optional();
    }

    @Override
    public List<FileHeader> files(Import source) {
        return jdbc.sql("""
                select path, case when path='pom.xml' or right(path,8)='/pom.xml'
                    then case when octet_length(content)<=1048576 then content end
                    end as pom
                from repository_import_file where import_id=:id order by path
                """).param("id", source.id()).query((rs, i) -> new FileHeader(rs.getString("path"), rs.getString("pom"))).list();
    }

    @Override
    public List<Match> search(Import source, String query, String prefix, int offset, int limit) {
        String directory = prefix.endsWith("/") ? prefix : prefix + "/";
        return jdbc.sql("""
                select f.path, l.number,
                       substr(l.text,greatest(1,m.position-100),360) as snippet,
                       (m.position>101 or char_length(l.text)>greatest(1,m.position-100)+359) as partial
                from (
                    select path,content from repository_import_file
                    where import_id=:id and path !~* '(^|/)[.](work|pytest_cache|ruff_cache|mypy_cache|tox|cache)(/|$)'
                        and (:prefix='' or starts_with(path,:directory) or path=:prefix)
                        and strpos(lower(content),lower(:query))>0
                ) f
                cross join lateral regexp_split_to_table(f.content,chr(10)) with ordinality as l(text,number)
                cross join lateral (select strpos(lower(l.text),lower(:query)) as position) m
                where m.position>0 order by f.path,l.number offset :offset limit :limit
                """).param("id", source.id()).param("query", query).param("prefix", prefix)
                .param("directory", directory).param("offset", offset).param("limit", limit)
                .query((rs, i) -> new Match(rs.getString("path"), rs.getInt("number"), rs.getString("snippet"),
                        rs.getBoolean("partial"))).list();
    }

    @Override
    public List<Line> read(Import source, String path, int startLine, int endLine) {
        return jdbc.sql("""
                select l.number,left(l.text,1800) as text,char_length(l.text)>1800 as partial
                from repository_import_file f
                cross join lateral regexp_split_to_table(
                    case when right(f.content,1)=chr(10) then left(f.content,-1) else f.content end,chr(10)
                ) with ordinality as l(text,number)
                where f.import_id=:id and f.path=:path and f.content<>'' and l.number between :start and :end
                order by l.number
                """).param("id", source.id()).param("path", path).param("start", startLine).param("end", endLine)
                .query((rs, i) -> new Line(rs.getInt("number"), rs.getString("text"), rs.getBoolean("partial"))).list();
    }

    private JdbcClient.StatementSpec scoped(String sql, ActorContext actor) {
        return jdbc.sql(sql).param("workspace", actor.workspaceId()).param("owner", actor.userId());
    }

    private static Import readImport(ResultSet rs, int row) throws SQLException {
        return new Import(rs.getObject("id", UUID.class), rs.getString("root_name"), rs.getInt("next_batch"),
                rs.getString("pending_path"), rs.getInt("next_part"), rs.getLong("file_count"),
                rs.getObject("run_id", UUID.class), rs.getString("launch_hash"), rs.getObject("project_id", UUID.class));
    }
}
