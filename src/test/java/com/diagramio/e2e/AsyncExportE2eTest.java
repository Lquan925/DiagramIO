package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.*;
import com.diagramio.infrastructure.export.JdbcExportJobRepository;
import com.diagramio.domain.export.ExportJobStatus;
import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

class AsyncExportE2eTest extends E2eTestBase {
    static final String SECRET="b".repeat(64);
    static final GenericContainer<?> redis=new GenericContainer<>("redis:7.4.2-alpine").withExposedPorts(6379).withCommand("redis-server","--requirepass",SECRET);
    static final GenericContainer<?> minio=new GenericContainer<>("cgr.dev/chainguard/minio:latest").withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER","minioadmin").withEnv("MINIO_ROOT_PASSWORD","minioadmin").withCommand("server","/tmp/async-exports")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).forStatusCode(200));
    static final Path secret;
    static {
        try {secret=Files.createTempFile("async-queue-test-",".txt");Files.writeString(secret,SECRET);secret.toFile().deleteOnExit();}
        catch(Exception e){throw new ExceptionInInitializerError(e);}
        redis.start();minio.start();
    }
    @DynamicPropertySource static void settings(DynamicPropertyRegistry p) {
        p.add("export.async.enabled",()->true);p.add("export.async.publisher-enabled",()->true);p.add("export.async.worker-enabled",()->true);
        p.add("export.async.queue-host",redis::getHost);p.add("export.async.queue-port",()->redis.getMappedPort(6379));p.add("export.async.password-file",()->secret.toString());
        p.add("export.async.lease-duration",()->"3s");p.add("export.async.heartbeat",()->"500ms");p.add("export.async.reclaim-idle",()->"4s");
        p.add("rate-limit.throttling.authenticated-max-requests",()->10000);
        p.add("storage.minio.enabled",()->true);p.add("storage.minio.endpoint",()->"http://"+minio.getHost()+":"+minio.getMappedPort(9000));
        p.add("storage.minio.public-endpoint",()->"http://"+minio.getHost()+":"+minio.getMappedPort(9000));
        p.add("storage.minio.access-key",()->"minioadmin");p.add("storage.minio.secret-key",()->"minioadmin");p.add("storage.minio.bucket",()->"async-e2e");
    }
    @Autowired JdbcExportJobRepository jobs;
    @Test void authenticatedPostCompletesAndReturnsRealMinioDownload() throws Exception {
        var owner=registerAndLogin();String id=createDiagramId(owner);
        assertError(post(API+"/diagrams/"+id+"/exports").json(obj("format","json")).send(),401);
        var other=registerAndLogin();assertError(post(API+"/diagrams/"+id+"/exports").as(other).json(obj("format","json")).send(),403);
        var accepted=post(API+"/diagrams/"+id+"/exports").as(owner).json(obj("format","json")).send();assertStatus(accepted,202);
        UUID job=UUID.fromString(accepted.json().path("jobId").asText());long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
        while(System.nanoTime()<deadline && jobs.findById(job).orElseThrow().status()!=ExportJobStatus.COMPLETED)Thread.sleep(100);
        assertThat(jobs.findById(job).orElseThrow().status()).isEqualTo(ExportJobStatus.COMPLETED);
        var result=get(API+"/exports/"+job).as(owner).send();assertStatus(result,200);
        var url=result.json().path("downloadUrl").asText();if(url.isBlank())url=result.json().path("url").asText();
        assertThat(url).startsWith("http");assertThat(get(url).send().status()).isEqualTo(200);
    }
    @Test void redisOutageStillAcceptsDurablyAndRecoversAfterResume() throws Exception {
        var owner=registerAndLogin();String id=createDiagramId(owner);
        redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
        try {
            var accepted=post(API+"/diagrams/"+id+"/exports").as(owner).json(obj("format","json")).send();assertStatus(accepted,202);
            UUID job=UUID.fromString(accepted.json().path("jobId").asText());assertThat(jobs.findById(job)).isPresent();
            redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
            long deadline=System.nanoTime()+Duration.ofSeconds(60).toNanos();
            while(System.nanoTime()<deadline && jobs.findById(job).orElseThrow().status()!=ExportJobStatus.COMPLETED)Thread.sleep(200);
            assertThat(jobs.findById(job).orElseThrow().status()).isEqualTo(ExportJobStatus.COMPLETED);
        } finally {
            if(Boolean.TRUE.equals(redis.getDockerClient().inspectContainerCmd(redis.getContainerId()).exec().getState().getPaused()))
                redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }
}
