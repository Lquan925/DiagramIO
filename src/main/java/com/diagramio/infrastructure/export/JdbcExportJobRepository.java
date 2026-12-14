package com.diagramio.infrastructure.export;

import com.diagramio.domain.export.*;
import com.diagramio.domain.diagram.DiagramData;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Uses the physical Primary, its own short JDBC transactions, and the DB clock after row lock. */
public final class JdbcExportJobRepository implements ExportJobRepository, ExportSubmissionStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final JdbcTemplate submissionDb;
    private final boolean databaseSnapshots;
    public JdbcExportJobRepository(DataSource primary, ObjectMapper mapper) {
        this(primary,mapper,new JdbcTemplate(primary));
    }
    public JdbcExportJobRepository(DataSource primary,ObjectMapper mapper,JdbcTemplate submissionDb) {
        this(primary,mapper,submissionDb,false);
    }
    public JdbcExportJobRepository(DataSource primary,ObjectMapper mapper,JdbcTemplate submissionDb,boolean databaseSnapshots) {
        this.databaseSnapshots=databaseSnapshots;
        db=new JdbcTemplate(primary); tx=new TransactionTemplate(new DataSourceTransactionManager(primary)); this.mapper=mapper;this.submissionDb=submissionDb;
    }
    private <T> T transaction(Supplier<T> work) { return tx.execute(s -> work.get()); }
    private String encode(ExportJob j) {
        try { return mapper.writeValueAsString(j); } catch (Exception e) { throw new IllegalStateException("Cannot encode export state",e); }
    }
    private ExportJob decode(String s) {
        try { return mapper.readValue(s, ExportJob.class); } catch (Exception e) { throw new IllegalStateException("Invalid persisted export state",e); }
    }
    private Instant now() { return db.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant(); }
    private void insert(ExportJob job,int max) {
        if (job.status()!=ExportJobStatus.PENDING || max<1) throw new IllegalArgumentException("PENDING job and positive policy required");
        db.update("INSERT INTO export_jobs(job_id,job_json,status,attempt_count,max_attempts) VALUES (?,CAST(? AS jsonb),?,0,?)",
                job.jobId(),encode(job),job.status().name(),max);
    }
    @Override public void insert(ExportJob job) { transaction(() -> { insert(job,3); return null; }); }
    @Override public void submit(ExportJob job, ExportSnapshot s,int max) {
        if (!job.snapshotRef().equals(s.snapshotId()) || !job.diagramId().equals(s.diagramId())) throw new IllegalArgumentException("Snapshot mismatch");
        if(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(submissionDb.getDataSource())) {
            persistSubmission(submissionDb,job,s,max);
        } else {
            if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                throw new IllegalStateException("Export submission must share the transaction DataSource");
            transaction(() -> {persistSubmission(db,job,s,max);return null;});
        }
    }
    private void persistSubmission(JdbcTemplate jdbc,ExportJob job,ExportSnapshot snapshot,int max) {
        if(max<1 || job.status()!=ExportJobStatus.PENDING)throw new IllegalArgumentException("Invalid submission");
        Instant time=jdbc.queryForObject("SELECT clock_timestamp()",java.sql.Timestamp.class).toInstant();
        var stored=ExportJob.pending(job.jobId(),job.diagramId(),job.requestedBy(),job.format(),job.snapshotRef(),time);
        jdbc.update("INSERT INTO export_jobs(job_id,job_json,status,attempt_count,max_attempts) VALUES (?,CAST(? AS jsonb),'PENDING',0,?)",stored.jobId(),encode(stored),max);
        if(databaseSnapshots) captureRevision(jdbc,snapshot);
        else jdbc.update("INSERT INTO export_snapshots VALUES (?,?,?,?,CAST(? AS jsonb),?)",snapshot.snapshotId(),snapshot.diagramId(),snapshot.diagramVersion(),snapshot.title(),snapshot.data().json(),java.sql.Timestamp.from(snapshot.capturedAt()));
        jdbc.update("INSERT INTO export_outbox(job_id) VALUES (?)",job.jobId());
    }
    /** Primary-only projection, no JSON payload or Redis cache. Used only by export ACL checks. */
    public Optional<com.diagramio.domain.diagram.Diagram> findAccessMetadata(UUID id) {
        JdbcTemplate jdbc=org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(submissionDb.getDataSource())?submissionDb:db;
        return jdbc.query("SELECT id,title,version,is_public,owner_id FROM diagrams WHERE id=?",(rs,n)->{
            var d=new com.diagramio.domain.diagram.Diagram();d.setId(rs.getObject("id",UUID.class));
            d.setTitle(rs.getString("title"));d.setVersion(rs.getInt("version"));d.setPublic(rs.getBoolean("is_public"));
            d.setOwnerId(rs.getObject("owner_id",UUID.class));d.setData(DiagramData.EMPTY);return d;
        },id).stream().findFirst();
    }
    private void captureRevision(JdbcTemplate jdbc,ExportSnapshot snapshot) {
        if(!snapshot.snapshotId().equals(ExportSnapshot.referenceFor(snapshot.diagramId(),snapshot.diagramVersion())))
            throw new IllegalArgumentException("Revision snapshot reference required");
        // Lock order: diagram SHARE, then revision mutex. Changes/deletes cannot race ACL+capture.
        var versions=jdbc.query("SELECT version FROM diagrams WHERE id=? FOR SHARE",(rs,n)->rs.getInt(1),snapshot.diagramId());
        if(versions.isEmpty())throw new com.diagramio.domain.exception.DiagramNotFoundException("Diagram not found");
        if(versions.getFirst()!=snapshot.diagramVersion())throw new com.diagramio.domain.exception.OptimisticLockConflictException(snapshot.diagramId(),snapshot.diagramVersion(),versions.getFirst());
        // Existing immutable revisions need no exclusive mutex: keep repeated POSTs parallel.
        if(revisionExists(jdbc,snapshot))return;
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))","export-snapshot:"+snapshot.diagramId());
        if(revisionExists(jdbc,snapshot))return; // Another transaction may have captured it while we waited.
        // Copy inside PostgreSQL: no 2 MB transfer/parse/serialization in the HTTP request.
        jdbc.update("INSERT INTO export_snapshots(snapshot_id,diagram_id,diagram_version,title,data,captured_at) SELECT ?,id,version,title,data,? FROM diagrams WHERE id=?",
                snapshot.snapshotId(),java.sql.Timestamp.from(snapshot.capturedAt()),snapshot.diagramId());
    }
    private boolean revisionExists(JdbcTemplate jdbc,ExportSnapshot snapshot) {
        var existing=jdbc.query("SELECT diagram_id,diagram_version FROM export_snapshots WHERE snapshot_id=?",(rs,n)->
                rs.getObject(1,UUID.class).equals(snapshot.diagramId()) && rs.getInt(2)==snapshot.diagramVersion(),snapshot.snapshotId());
        if(existing.isEmpty())return false;
        if(!existing.getFirst())throw new IllegalStateException("Snapshot revision mismatch");
        return true;
    }
    @Override public Optional<ExportJob> findById(UUID id) {
        return db.query("SELECT job_json FROM export_jobs WHERE job_id=?",(rs,n)->decode(rs.getString(1)),id).stream().findFirst();
    }
    public Optional<ExportSnapshot> snapshot(UUID id) {
        return db.query("SELECT * FROM export_snapshots WHERE snapshot_id=?",(rs,n)->new ExportSnapshot(
                rs.getObject("snapshot_id",UUID.class),rs.getObject("diagram_id",UUID.class),rs.getInt("diagram_version"),
                rs.getString("title"),DiagramData.fromStorage(rs.getString("data")),rs.getTimestamp("captured_at").toInstant()),id).stream().findFirst();
    }
    private void save(ExportJob j) {
        db.update("UPDATE export_jobs SET job_json=CAST(? AS jsonb),status=?,attempt_count=?,lease_expires_at=? WHERE job_id=?",
                encode(j),j.status().name(),j.attemptCount(),j.leaseExpiresAt()==null?null:java.sql.Timestamp.from(j.leaseExpiresAt()),j.jobId());
    }
    private Optional<ExportJob> change(UUID id, Function<ExportJob,ExportJob> action) {
        return transaction(() -> {
            var rows=db.query("SELECT job_json FROM export_jobs WHERE job_id=? FOR UPDATE",(rs,n)->decode(rs.getString(1)),id);
            if (rows.isEmpty()) return Optional.empty();
            try { var next=action.apply(rows.getFirst()); save(next); return Optional.of(next); }
            catch (IllegalStateException lost) { return Optional.empty(); }
        });
    }
    @Override public Optional<ExportJob> claim(UUID id,UUID token,Duration ttl,int max) {
        if (max<1) throw new IllegalArgumentException("Invalid attempts policy");
        return change(id,j -> {
            int storedMax=db.queryForObject("SELECT max_attempts FROM export_jobs WHERE job_id=?",Integer.class,id);
            return j.claim(token,now(),ttl,storedMax);
        });
    }
    @Override public Optional<ExportJob> renew(UUID id,ExportLease owner,Duration ttl) { return change(id,j->j.renew(owner,now(),ttl)); }
    @Override public boolean complete(UUID id,ExportLease owner,ExportArtifact artifact) { return change(id,j->j.complete(owner,artifact,now())).isPresent(); }
    @Override public boolean fail(UUID id,ExportLease owner,ExportFailure reason) { return change(id,j->j.fail(owner,reason,now())).isPresent(); }
    public record Dispatch(ExportJob job,UUID token) {}
    public Optional<Dispatch> nextDispatch() {
        return transaction(() -> {
            var ids=db.query("SELECT job_id FROM export_outbox WHERE published_at IS NULL AND (locked_until IS NULL OR locked_until<clock_timestamp()) ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED",(rs,n)->rs.getObject(1,UUID.class));
            if (ids.isEmpty()) return Optional.empty();
            UUID id=ids.getFirst(),token=UUID.randomUUID();
            db.update("UPDATE export_outbox SET dispatch_token=?,locked_until=clock_timestamp()+interval '5 seconds' WHERE job_id=?",token,id);
            return Optional.of(new Dispatch(findById(id).orElseThrow(),token));
        });
    }
    public void published(Dispatch d) {
        db.update("UPDATE export_outbox SET published_at=clock_timestamp(),locked_until=NULL WHERE job_id=? AND dispatch_token=?",d.job().jobId(),d.token());
    }
    public void redispatchLost() {
        db.update("UPDATE export_outbox o SET published_at=NULL WHERE published_at<clock_timestamp()-interval '30 seconds' AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.job_id=o.job_id AND (j.status='PENDING' OR (j.status='PROCESSING' AND j.lease_expires_at<=clock_timestamp())))");
    }
    public Map<String,Long> counts() {
        var result=new HashMap<String,Long>();db.query("SELECT status,count(*) FROM export_jobs GROUP BY status",rs->{result.put(rs.getString(1),rs.getLong(2));});return result;
    }
}
