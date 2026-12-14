package com.diagramio.infrastructure.export;

import static org.assertj.core.api.Assertions.*;
import com.diagramio.domain.export.*;
import com.diagramio.domain.diagram.DiagramData;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@Testcontainers(disabledWithoutDocker=true)
class AsyncExportPersistenceIntegrationTest {
    @Container static PostgreSQLContainer<?> pg=new PostgreSQLContainer<>("postgres:15-alpine");
    static final ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
    JdbcExportJobRepository jobs;JdbcTemplate db;
    @BeforeEach void init() {
        var ds=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
        Flyway.configure().dataSource(ds).load().migrate();db=new JdbcTemplate(ds);
        db.execute("TRUNCATE export_outbox,export_jobs,export_snapshots");jobs=new JdbcExportJobRepository(ds,mapper);
    }
    ExportSnapshot snapshot() {return new ExportSnapshot(UUID.randomUUID(),UUID.randomUUID(),1,"Original",DiagramData.EMPTY,Instant.now().minusSeconds(2));}
    ExportJob submit(ExportSnapshot s,int max) {
        var j=ExportJob.pending(UUID.randomUUID(),s.diagramId(),UUID.randomUUID(),ExportFormat.JSON,s.snapshotId(),s.capturedAt());
        jobs.submit(j,s,max);return jobs.findById(j.jobId()).orElseThrow();
    }
    void expire(ExportJob j) throws Exception {
        var past=Instant.now().minusSeconds(60);
        var expired=new ExportJob(j.jobId(),j.diagramId(),j.requestedBy(),j.format(),j.snapshotRef(),j.status(),past,past,null,null,null,j.attemptCount(),j.leaseToken(),past,past.plusSeconds(1));
        db.update("UPDATE export_jobs SET job_json=CAST(? AS jsonb),lease_expires_at=? WHERE job_id=?",mapper.writeValueAsString(expired),java.sql.Timestamp.from(expired.leaseExpiresAt()),j.jobId());
    }
    @Test void snapshotAndOutboxAreAtomicAndReadableByNewRepositoryInstance() throws Exception {
        var s=snapshot();var j=submit(s,3);
        var ds=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
        var second=new JdbcExportJobRepository(ds,mapper);
        assertThat(second.findById(j.jobId())).isPresent();var loaded=second.snapshot(s.snapshotId()).orElseThrow();
        assertThat(loaded.snapshotId()).isEqualTo(s.snapshotId());assertThat(loaded.title()).isEqualTo(s.title());
        assertThat(mapper.readTree(loaded.data().json())).isEqualTo(mapper.readTree(s.data().json()));
        assertThat(db.queryForObject("SELECT count(*) FROM export_outbox",Integer.class)).isEqualTo(1);
        var duplicate=ExportJob.pending(UUID.randomUUID(),s.diagramId(),null,ExportFormat.JSON,s.snapshotId(),s.capturedAt());
        assertThatThrownBy(()->jobs.submit(duplicate,s,3)).isInstanceOf(RuntimeException.class);
        assertThat(jobs.findById(duplicate.jobId())).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM export_jobs",Integer.class)).isEqualTo(1);
    }
    @Test void actualRowLockAllowsOneClaimAndStaleOwnerCannotPublish() throws Exception {
        var j=submit(snapshot(),3);var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(8)) {
            List<Future<Optional<ExportJob>>> futures=new ArrayList<>();
            for(int i=0;i<8;i++)futures.add(pool.submit(()->{start.await();return jobs.claim(j.jobId(),UUID.randomUUID(),Duration.ofSeconds(10),3);}));
            start.countDown();List<ExportJob> winners=new ArrayList<>();for(var f:futures)f.get(10,TimeUnit.SECONDS).ifPresent(winners::add);
            assertThat(winners).hasSize(1);var first=winners.getFirst();expire(first);
            assertThat(jobs.complete(j.jobId(),first.activeLease(),new ExportArtifact("old","application/json",2))).isFalse();
            var next=jobs.claim(j.jobId(),UUID.randomUUID(),Duration.ofSeconds(10),3).orElseThrow();
            assertThat(next.attemptCount()).isEqualTo(2);assertThat(jobs.renew(j.jobId(),first.activeLease(),Duration.ofSeconds(10))).isEmpty();
            assertThat(jobs.complete(j.jobId(),next.activeLease(),new ExportArtifact("new","application/json",2))).isTrue();
            assertThat(jobs.complete(j.jobId(),first.activeLease(),new ExportArtifact("late","application/json",2))).isFalse();
        }
    }
    @Test void storedAttemptBudgetCannotBeRaisedByWorkerConfiguration() throws Exception {
        var j=submit(snapshot(),1);var first=jobs.claim(j.jobId(),UUID.randomUUID(),Duration.ofSeconds(10),999).orElseThrow();expire(first);
        var exhausted=jobs.claim(j.jobId(),UUID.randomUUID(),Duration.ofSeconds(10),999).orElseThrow();
        assertThat(exhausted.status()).isEqualTo(ExportJobStatus.FAILED);assertThat(exhausted.attemptCount()).isEqualTo(1);
    }
    @Test void dispatchLeasePreventsConcurrentPublisherAndReconcilesLostMessage() {
        var j=submit(snapshot(),3);var d=jobs.nextDispatch().orElseThrow();assertThat(jobs.nextDispatch()).isEmpty();
        jobs.published(d);assertThat(jobs.nextDispatch()).isEmpty();
        db.update("UPDATE export_outbox SET published_at=clock_timestamp()-interval '60 seconds' WHERE job_id=?",j.jobId());
        jobs.redispatchLost();assertThat(jobs.nextDispatch()).isPresent();
    }
    UUID seedDiagram() {
        UUID user=UUID.randomUUID(),id=UUID.randomUUID();
        db.update("INSERT INTO users(id,username,email,password_hash) VALUES (?,?,?,'test-only')",user,"test-"+user,user+"@example.test");
        db.update("INSERT INTO diagrams(id,title,diagram_type,data,version,owner_id) VALUES (?,'Original','UML',CAST(? AS jsonb),1,?)",id,"{\"nodes\":[{\"id\":\"original\"}],\"edges\":[]}",user);
        return id;
    }
    JdbcExportJobRepository revisionStore() {
        var ds=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
        return new JdbcExportJobRepository(ds,mapper,new JdbcTemplate(ds),true);
    }
    ExportJob submitRevision(JdbcExportJobRepository repo,UUID id,int version) {
        UUID ref=ExportSnapshot.referenceFor(id,version);var time=Instant.now();
        var job=ExportJob.pending(UUID.randomUUID(),id,null,ExportFormat.JSON,ref,time);
        repo.submit(job,new ExportSnapshot(ref,id,version,"Metadata only",DiagramData.EMPTY,time),3);return job;
    }
    @Test void concurrentSubmissionsShareOneDurableRevisionAndPreserveOldContent() throws Exception {
        UUID id=seedDiagram();var repo=revisionStore();var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(8)) {
            List<Future<ExportJob>> futures=new ArrayList<>();
            for(int i=0;i<16;i++)futures.add(pool.submit(()->{start.await();return submitRevision(repo,id,1);}));
            start.countDown();for(var f:futures)assertThat(f.get(15,TimeUnit.SECONDS).snapshotRef()).isEqualTo(ExportSnapshot.referenceFor(id,1));
        }
        assertThat(db.queryForObject("SELECT count(*) FROM export_snapshots",Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM export_jobs",Integer.class)).isEqualTo(16);
        assertThat(db.queryForObject("SELECT count(*) FROM export_outbox",Integer.class)).isEqualTo(16);
        var original=repo.snapshot(ExportSnapshot.referenceFor(id,1)).orElseThrow();
        assertThat(original.title()).isEqualTo("Original");assertThat(original.data().json()).contains("original");
        db.update("UPDATE diagrams SET version=2,title='Changed',data=CAST(? AS jsonb) WHERE id=?","{\"nodes\":[],\"edges\":[]}",id);
        var second=submitRevision(repo,id,2);
        assertThat(repo.snapshot(second.snapshotRef()).orElseThrow().title()).isEqualTo("Changed");
        assertThat(repo.snapshot(original.snapshotId()).orElseThrow()).isEqualTo(original);
        assertThatThrownBy(()->submitRevision(repo,id,1)).isInstanceOf(com.diagramio.domain.exception.OptimisticLockConflictException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM export_jobs",Integer.class)).isEqualTo(17);
        assertThat(db.queryForObject("SELECT count(*) FROM export_outbox",Integer.class)).isEqualTo(17);
    }
    @Test void metadataProjectionChecksCurrentAclWithoutLoadingPayload() {
        UUID id=seedDiagram();var repo=revisionStore();var lookup=com.diagramio.domain.access.DiagramAccess.usingLookup(repo::findAccessMetadata);
        var other=com.diagramio.domain.access.Caller.user(UUID.randomUUID());
        assertThat(repo.findAccessMetadata(id).orElseThrow().getData()).isEqualTo(DiagramData.EMPTY);
        assertThatThrownBy(()->lookup.require(id,other,com.diagramio.domain.access.Permission.VIEW)).isInstanceOf(com.diagramio.domain.exception.ForbiddenException.class);
        db.update("UPDATE diagrams SET is_public=true,version=version+1 WHERE id=?",id);
        assertThat(lookup.require(id,other,com.diagramio.domain.access.Permission.VIEW).getId()).isEqualTo(id);
        db.update("UPDATE diagrams SET is_public=false,version=version+1 WHERE id=?",id);
        assertThatThrownBy(()->lookup.require(id,other,com.diagramio.domain.access.Permission.VIEW)).isInstanceOf(com.diagramio.domain.exception.ForbiddenException.class);
        db.update("DELETE FROM diagrams WHERE id=?",id);
        assertThatThrownBy(()->lookup.require(id,other,com.diagramio.domain.access.Permission.VIEW)).isInstanceOf(com.diagramio.domain.exception.DiagramNotFoundException.class);
    }

}
