package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.export.DiagramObjectStorage;
import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportContent;
import com.diagramio.domain.export.ExportFailure;
import com.diagramio.domain.export.ExportFormat;
import com.diagramio.domain.export.ExportJob;
import com.diagramio.domain.export.ExportJobRepository;
import com.diagramio.domain.export.ExportLease;
import com.diagramio.domain.export.ExportRenderer;
import com.diagramio.domain.export.ExportSnapshot;
import com.diagramio.domain.export.ExportStorage;
import com.diagramio.domain.export.PresignedDownload;
import com.fasterxml.jackson.databind.JsonNode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

class MinioValetKeyE2eTest extends E2eTestBase {

    private static final GenericContainer<?> minio = new GenericContainer<>("cgr.dev/chainguard/minio:latest")
            .withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER", "minioadmin")
            .withEnv("MINIO_ROOT_PASSWORD", "minioadmin")
            .withCommand("server", "/tmp/minio-data")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).forStatusCode(200));

    static {
        minio.start();
    }

    private static final HttpClient DIRECT_HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @DynamicPropertySource
    static void minioProperties(DynamicPropertyRegistry registry) {
        String endpoint = "http://" + minio.getHost() + ":" + minio.getMappedPort(9000);
        registry.add("storage.minio.enabled", () -> "true");
        registry.add("storage.minio.endpoint", () -> endpoint);
        registry.add("storage.minio.public-endpoint", () -> endpoint);
        registry.add("storage.minio.access-key", () -> "minioadmin");
        registry.add("storage.minio.secret-key", () -> "minioadmin");
        registry.add("storage.minio.bucket", () -> "diagramio-e2e-exports");
        registry.add("storage.minio.presign-ttl", () -> "60s");
    }

    @Autowired
    private ExportJobRepository exportJobRepository;

    @Autowired
    private ExportRenderer exportRenderer;

    @Autowired
    private ExportStorage exportStorage;

    @Autowired
    private DiagramObjectStorage objectStorage;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void downloadUrlIssuesGetOnlyValetKeyForJsonSvgAndPngWithFullAccessControl() throws Exception {
        Actor owner = registerAndLogin();
        Actor other = registerAndLogin();
        String id = createDiagramId(owner);
        setData(owner, id, JSON.readTree("""
                {
                  "nodes": [
                    {"id": "n1", "label": "Auth <Service> & DB", "x": 40, "y": 40},
                    {"id": "n2", "label": "MinIO Storage", "x": 280, "y": 140}
                  ],
                  "edges": [{"source": "n1", "target": "n2"}]
                }
                """));

        // Private diagram blocks anonymous and non-owner callers before touching storage.
        assertError(get(API + "/diagrams/" + id + "/download-url?format=json").send(), 401);
        assertError(get(API + "/diagrams/" + id + "/download-url?format=png").as(other).send(), 403);
        assertError(get(API + "/diagrams/" + UUID.randomUUID() + "/download-url").as(owner).send(), 404);
        assertError(get(API + "/diagrams/" + id + "/download-url?format=pdf").as(owner).send(), 400);

        // Owner downloads JSON, SVG, PNG directly from MinIO via Pre-signed URL without Authorization header.
        Res jsonMeta = get(API + "/diagrams/" + id + "/download-url?format=json").as(owner).send();
        assertStatus(jsonMeta, 200);
        String jsonUrl = jsonMeta.json().path("downloadUrl").asText();
        HttpResponse<byte[]> directJson = directRequest("GET", jsonUrl, null);
        assertThat(directJson.statusCode()).isEqualTo(200);
        JsonNode exportedJson = JSON.readTree(directJson.body());
        assertThat(exportedJson.path("diagramId").asText()).isEqualTo(id);
        assertThat(exportedJson.path("data").path("nodes").get(0).path("label").asText())
                .isEqualTo("Auth <Service> & DB");

        // Valet Key is strictly GET-only: MinIO rejects PUT and DELETE on the signed URL.
        assertThat(directRequest("PUT", jsonUrl, "tamper").statusCode()).isEqualTo(403);
        assertThat(directRequest("DELETE", jsonUrl, null).statusCode()).isEqualTo(403);

        // SVG rendering + XML escaping over direct MinIO download.
        Res svgMeta = get(API + "/diagrams/" + id + "/download-url?format=svg").as(owner).send();
        assertStatus(svgMeta, 200);
        HttpResponse<byte[]> directSvg = directRequest("GET", svgMeta.json().path("downloadUrl").asText(), null);
        assertThat(directSvg.statusCode()).isEqualTo(200);
        String svgText = new String(directSvg.body(), StandardCharsets.UTF_8);
        assertThat(svgText).contains("<svg").contains("Auth &lt;Service&gt; &amp; DB").contains("MinIO Storage");

        // PNG rendering decoded via ImageIO after direct MinIO download.
        Res pngMeta = get(API + "/diagrams/" + id + "/download-url?format=png").as(owner).send();
        assertStatus(pngMeta, 200);
        HttpResponse<byte[]> directPng = directRequest("GET", pngMeta.json().path("downloadUrl").asText(), null);
        assertThat(directPng.statusCode()).isEqualTo(200);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(directPng.body()));
        assertThat(image).isNotNull();
        assertThat(image.getWidth()).isGreaterThanOrEqualTo(480);
        assertThat(image.getHeight()).isGreaterThanOrEqualTo(240);

        // Share token access + revocation + expiry + public toggle + delete.
        JsonNode share = createShare(owner, id, "view");
        String shareId = share.path("id").asText();
        String token = share.path("shareToken").asText();
        assertStatus(get(API + "/diagrams/" + id + "/download-url?format=json").share(token).send(), 200);

        setPublic(owner, id, true);
        assertStatus(get(API + "/diagrams/" + id + "/download-url?format=json").send(), 200);
        setPublic(owner, id, false);
        assertError(get(API + "/diagrams/" + id + "/download-url?format=json").send(), 401);

        // Updating diagram to newer version issues fresh v2 content, never stale v1.
        JsonNode beforeUpdate = getDiagram(owner, id);
        updateDiagram(owner, id, "Updated Flow", "UML", beforeUpdate.path("version").asInt(), dataWith("v-next"), false);
        Res vNextMeta = get(API + "/diagrams/" + id + "/download-url?format=json").as(owner).send();
        assertStatus(vNextMeta, 200);
        HttpResponse<byte[]> vNextFile = directRequest("GET", vNextMeta.json().path("downloadUrl").asText(), null);
        assertThat(JSON.readTree(vNextFile.body()).path("data")).isEqualTo(dataWith("v-next"));

        // Expired share link denied.
        jdbc.update("update diagram_shares set expires_at = ? where id = ?",
                Timestamp.from(Instant.now().minusSeconds(60)), UUID.fromString(shareId));
        assertError(get(API + "/diagrams/" + id + "/download-url?format=json").share(token).send(), 401);

        // Revoked share link denied; deleted diagram returns 404.
        assertStatus(delete(API + "/diagrams/" + id + "/shares/" + shareId).as(owner).send(), 204);
        assertError(get(API + "/diagrams/" + id + "/download-url?format=json").share(token).send(), 401);
        assertStatus(delete(API + "/diagrams/" + id).as(owner).send(), 204);
        assertError(get(API + "/diagrams/" + id + "/download-url?format=json").as(owner).send(), 404);
    }

    @Test
    void exportJobEndpointReChecksAccessAndShortTtlPresignedUrlExpiresInMinio() throws Exception {
        Actor owner = registerAndLogin();
        Actor other = registerAndLogin();
        String diagramIdStr = createDiagramId(owner);
        UUID diagramId = UUID.fromString(diagramIdStr);
        setData(owner, diagramIdStr, dataWith("export-node"));
        String editToken = shareToken(owner, diagramIdStr, "edit");

        Instant now = Instant.now().minusSeconds(5);
        UUID pendingId = UUID.randomUUID();
        exportJobRepository.insert(ExportJob.pending(pendingId, diagramId, null, ExportFormat.JSON,
                UUID.randomUUID(), now));

        UUID failedId = UUID.randomUUID();
        exportJobRepository.insert(ExportJob.pending(failedId, diagramId, null, ExportFormat.SVG,
                UUID.randomUUID(), now));
        ExportJob claimedFail = exportJobRepository.claim(failedId, UUID.randomUUID(), Duration.ofSeconds(30), 3)
                .orElseThrow();
        assertThat(exportJobRepository.fail(failedId, claimedFail.activeLease(), ExportFailure.RENDER_FAILED)).isTrue();

        UUID completedId = UUID.randomUUID();
        ExportSnapshot snapshot = new ExportSnapshot(UUID.randomUUID(), diagramId, 2, "My Diagram",
                DiagramData.of(dataWith("export-node").toString()), now);
        exportJobRepository.insert(ExportJob.pending(completedId, diagramId, null, ExportFormat.JSON,
                snapshot.snapshotId(), now));
        ExportJob claimedCompleted = exportJobRepository.claim(completedId, UUID.randomUUID(),
                Duration.ofSeconds(30), 3).orElseThrow();
        ExportContent rendered = exportRenderer.render(snapshot, ExportFormat.JSON);
        ExportArtifact stored = exportStorage.store(completedId, claimedCompleted.activeLease(), rendered);
        assertThat(stored.objectKey()).isEqualTo("exports/" + completedId + "/1/result.json");
        assertThat(exportJobRepository.complete(completedId, claimedCompleted.activeLease(), stored)).isTrue();

        // Attempt 2 produces a separate immutable key and never overwrites attempt 1.
        ExportArtifact attempt2Artifact = exportStorage.store(completedId, new ExportLease(UUID.randomUUID(), 2), rendered);
        assertThat(attempt2Artifact.objectKey()).isEqualTo("exports/" + completedId + "/2/result.json");
        assertThat(attempt2Artifact.objectKey()).isNotEqualTo(stored.objectKey());

        // Non-completed and failed jobs do not include downloadUrl.
        Res pendingRes = get(API + "/exports/" + pendingId).as(owner).send();
        assertStatus(pendingRes, 200);
        assertThat(pendingRes.json().path("status").asText()).isEqualTo("PENDING");
        assertThat(pendingRes.json().path("downloadUrl").isNull()).isTrue();

        Res failedRes = get(API + "/exports/" + failedId).as(owner).send();
        assertStatus(failedRes, 200);
        assertThat(failedRes.json().path("status").asText()).isEqualTo("FAILED");
        assertThat(failedRes.json().path("failureCode").asText()).isEqualTo("RENDER_FAILED");
        assertThat(failedRes.json().path("downloadUrl").isNull()).isTrue();

        // Completed job enforces DiagramAccess, hides objectKey, and issues working Valet Key.
        assertError(get(API + "/exports/" + completedId).send(), 401);
        assertError(get(API + "/exports/" + completedId).as(other).send(), 403);
        assertError(get(API + "/exports/" + UUID.randomUUID()).as(owner).send(), 404);

        Res completedRes = get(API + "/exports/" + completedId).share(editToken).send();
        assertStatus(completedRes, 200);
        assertThat(completedRes.json().has("objectKey")).isFalse();
        assertThat(completedRes.body()).doesNotContain("\"objectKey\"");
        String downloadUrl = completedRes.json().path("downloadUrl").asText();
        HttpResponse<byte[]> directFile = directRequest("GET", downloadUrl, null);
        assertThat(directFile.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(directFile.body()).path("diagramId").asText()).isEqualTo(diagramIdStr);

        // Short-TTL (2s) Valet Key works immediately and expires in MinIO afterwards.
        PresignedDownload shortLived = objectStorage.presignGet(stored, "short.json", Duration.ofSeconds(2));
        assertThat(directRequest("GET", shortLived.url(), null).statusCode()).isEqualTo(200);
        Thread.sleep(2600);
        assertThat(directRequest("GET", shortLived.url(), null).statusCode()).isEqualTo(403);

        // Deleting diagram immediately denies previously completed export job lookup.
        assertStatus(delete(API + "/diagrams/" + diagramIdStr).as(owner).send(), 204);
        assertError(get(API + "/exports/" + completedId).as(owner).send(), 404);
    }

    private static HttpResponse<byte[]> directRequest(String method, String url, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return DIRECT_HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
