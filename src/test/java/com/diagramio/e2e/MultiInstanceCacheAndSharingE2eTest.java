package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.diagramio.DiagramioApplication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Automated two-instance integration test against a single shared PostgreSQL container.
 * Verifies cross-instance consistency when {@code cache.mode=disabled} and demonstrates
 * stale-read/stale-permission risk when un-synchronized {@code cache.mode=local} is used.
 */
@Testcontainers
class MultiInstanceCacheAndSharingE2eTest {

    private static final String API = "/api/v1";
    private static final String PASSWORD = "Passw0rd!123";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Test
    void disabledCacheKeepsWritesRestorePermissionsAndExpiryConsistentAcrossInstances() {
        try (Instance instanceA = startInstance("disabled", true);
             Instance instanceB = startInstance("disabled", false)) {

            String ownerToken = registerAndLogin(instanceA, "owner");
            String otherToken = registerAndLogin(instanceA, "other");

            String id = createDiagram(instanceA, ownerToken, "Multi-instance UML", "UML");
            JsonNode v1State = updateDiagram(instanceA, ownerToken, null, id, "Multi-instance UML", "UML",
                    1, dataWith("v1"), false);
            assertThat(v1State.path("version").asInt()).isEqualTo(2);

            String versionId = createVersion(instanceA, ownerToken, id, "Snapshot v1");
            JsonNode v2State = updateDiagram(instanceA, ownerToken, null, id, "Multi-instance UML", "UML",
                    2, dataWith("v2"), true);
            assertThat(v2State.path("version").asInt()).isEqualTo(3);

            JsonNode editShare = createShare(instanceA, ownerToken, id, "edit");
            JsonNode viewShare = createShare(instanceA, ownerToken, id, "view");
            JsonNode expiredShare = createShare(instanceA, ownerToken, id, "view");
            JsonNode legacyShare = createShare(instanceA, ownerToken, id, "view");

            String editToken = editShare.path("shareToken").asText();
            String viewToken = viewShare.path("shareToken").asText();
            String expiredToken = expiredShare.path("shareToken").asText();
            String legacyToken = legacyShare.path("shareToken").asText();
            String editShareId = editShare.path("id").asText();

            JdbcTemplate jdbc = instanceA.context().getBean(JdbcTemplate.class);
            jdbc.update("update diagram_shares set expires_at = ? where id = ?",
                    Timestamp.from(Instant.now().minusSeconds(60)),
                    UUID.fromString(expiredShare.path("id").asText()));
            jdbc.update("update diagram_shares set expires_at = null where id = ?",
                    UUID.fromString(legacyShare.path("id").asText()));

            // Instance B serves v2 across all caller roles.
            assertDiagramData(instanceB, id, ownerToken, null, "v2", 3);
            assertDiagramData(instanceB, id, otherToken, editToken, "v2", 3);
            assertDiagramData(instanceB, id, otherToken, viewToken, "v2", 3);
            assertDiagramData(instanceB, id, null, null, "v2", 3);
            assertShareData(instanceB, viewToken, "v2", 3, "view");

            // Edit on Instance A -> immediately visible on Instance B.
            JsonNode v3State = updateDiagram(instanceA, null, editToken, id, "Multi-instance UML", "UML",
                    3, dataWith("v3"), null);
            assertThat(v3State.path("version").asInt()).isEqualTo(4);
            assertDiagramData(instanceB, id, ownerToken, null, "v3", 4);
            assertDiagramData(instanceB, id, null, viewToken, "v3", 4);

            // Restore on Instance A via edit X-Share-Token -> Instance B immediately serves v1 and incremented version.
            Res restored = send(instanceA, "POST", API + "/diagrams/" + id + "/versions/" + versionId + "/restore",
                    null, editToken, obj("expectedVersion", v3State.path("version").asInt()));
            assertStatus(restored, 200);
            assertThat(restored.json().path("diagramId").asText()).isEqualTo(id);
            assertThat(restored.json().path("data")).isEqualTo(dataWith("v1"));
            int restoredVersion = restored.json().path("version").asInt();
            assertThat(restoredVersion).isGreaterThan(4);

            String backupId = restored.json().path("backupVersion").path("id").asText();
            Res backupDetail = send(instanceB, "GET", API + "/diagrams/" + id + "/versions/" + backupId,
                    ownerToken, null, null);
            assertStatus(backupDetail, 200);
            assertThat(backupDetail.json().path("data")).isEqualTo(dataWith("v3"));

            assertDiagramData(instanceB, id, ownerToken, null, "v1", restoredVersion);
            assertDiagramData(instanceB, id, otherToken, editToken, "v1", restoredVersion);
            assertDiagramData(instanceB, id, otherToken, viewToken, "v1", restoredVersion);
            assertDiagramData(instanceB, id, null, null, "v1", restoredVersion);
            assertShareData(instanceB, viewToken, "v1", restoredVersion, "view");

            // Privatize on Instance A -> anonymous denied on Instance B, share token still works.
            updateDiagram(instanceA, ownerToken, null, id, "Multi-instance UML", "UML",
                    restoredVersion, dataWith("v1"), false);
            assertStatus(send(instanceB, "GET", API + "/diagrams/" + id, null, null, null), 401);
            assertDiagramData(instanceB, id, null, viewToken, "v1", restoredVersion + 1);

            // Downgrade edit -> view on Instance A -> Instance B rejects edit immediately.
            Res downgraded = send(instanceA, "PATCH", API + "/diagrams/" + id + "/shares/" + editShareId,
                    ownerToken, null, obj("role", "view"));
            assertStatus(downgraded, 200);
            assertStatus(putDiagram(instanceB, null, editToken, id, "Denied", "UML",
                    restoredVersion + 1, dataWith("denied"), null), 403);
            assertThat(send(instanceB, "GET", API + "/shares/" + editToken, null, null, null)
                    .json().path("role").asText()).isEqualTo("view");

            // Revoke on Instance A -> Instance B returns 404/401 immediately.
            assertStatus(send(instanceA, "DELETE", API + "/diagrams/" + id + "/shares/" + editShareId,
                    ownerToken, null, null), 204);
            assertStatus(send(instanceB, "GET", API + "/shares/" + editToken, null, null, null), 404);
            assertStatus(send(instanceB, "GET", API + "/diagrams/" + id, null, editToken, null), 401);

            // Expired share fails on Instance B while owner JWT and legacy null-expiry share continue working.
            assertStatus(send(instanceB, "GET", API + "/shares/" + expiredToken, null, null, null), 404);
            assertStatus(send(instanceB, "GET", API + "/diagrams/" + id, null, expiredToken, null), 401);
            assertDiagramData(instanceB, id, ownerToken, expiredToken, "v1", restoredVersion + 1);
            assertShareData(instanceB, legacyToken, "v1", restoredVersion + 1, "view");
            assertDiagramData(instanceB, id, null, legacyToken, "v1", restoredVersion + 1);

            // Delete diagram on Instance A -> Instance B returns 404 for diagram and remaining share links.
            assertStatus(send(instanceA, "DELETE", API + "/diagrams/" + id, ownerToken, null, null), 204);
            assertStatus(send(instanceB, "GET", API + "/diagrams/" + id, ownerToken, null, null), 404);
            assertStatus(send(instanceB, "GET", API + "/shares/" + viewToken, null, null, null), 404);
            assertStatus(send(instanceB, "GET", API + "/shares/" + legacyToken, null, null, null), 404);
        }
    }

    @Test
    void localCacheAcrossTwoInstancesServesStaleDataAndRevokedTokenUntilTtl() {
        try (Instance instanceA = startInstance("local", true);
             Instance instanceB = startInstance("local", false)) {

            String ownerToken = registerAndLogin(instanceA, "localowner");
            String id = createDiagram(instanceA, ownerToken, "Local Cache Risk", "UML");
            updateDiagram(instanceA, ownerToken, null, id, "Local Cache Risk", "UML", 1, dataWith("v1"), true);
            JsonNode share = createShare(instanceA, ownerToken, id, "edit");
            String shareId = share.path("id").asText();
            String token = share.path("shareToken").asText();

            // Warm Instance B's local diagram & share caches.
            assertDiagramData(instanceB, id, null, null, "v1", 2);
            assertShareData(instanceB, token, "v1", 2, "edit");
            assertDiagramData(instanceB, id, null, token, "v1", 2);

            // Mutate, privatize, and revoke on Instance A.
            updateDiagram(instanceA, ownerToken, null, id, "Local Cache Risk", "UML", 2, dataWith("v2"), false);
            assertStatus(send(instanceA, "DELETE", API + "/diagrams/" + id + "/shares/" + shareId,
                    ownerToken, null, null), 204);

            // Instance A sees fresh state immediately.
            assertStatus(send(instanceA, "GET", API + "/diagrams/" + id, null, null, null), 401);
            assertStatus(send(instanceA, "GET", API + "/shares/" + token, null, null, null), 404);
            assertDiagramData(instanceA, id, ownerToken, null, "v2", 3);

            // Instance B has no cross-instance invalidation and serves stale v1 + revoked share until TTL expires.
            assertDiagramData(instanceB, id, null, null, "v1", 2);
            assertShareData(instanceB, token, "v1", 2, "edit");
            assertDiagramData(instanceB, id, null, token, "v1", 2);
        }
    }

    private static Instance startInstance(String cacheMode, boolean runFlyway) {
        ConfigurableApplicationContext context = new SpringApplicationBuilder(DiagramioApplication.class)
                .web(WebApplicationType.SERVLET)
                .registerShutdownHook(false)
                .run(
                        "--server.port=0",
                        "--spring.datasource.url=" + postgres.getJdbcUrl(),
                        "--spring.datasource.username=" + postgres.getUsername(),
                        "--spring.datasource.password=" + postgres.getPassword(),
                        "--spring.datasource.hikari.maximum-pool-size=5",
                        "--spring.flyway.enabled=" + runFlyway,
                        "--spring.jmx.enabled=false",
                        "--jwt.secret=multi-instance-shared-secret-at-least-32-chars",
                        "--cache.mode=" + cacheMode,
                        "--cache.diagram-ttl=5m",
                        "--cache.share-ttl=5m",
                        "--rate-limit.auth.max-requests=10000",
                        "--sample-account.action=keep",
                        "--spring.main.banner-mode=off"
                );
        int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        return new Instance(context, port);
    }

    private static String registerAndLogin(Instance instance, String prefix) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String username = prefix + suffix;
        String email = username + "@e2e.test";
        assertStatus(send(instance, "POST", API + "/auth/register", null, null,
                obj("username", username, "email", email, "password", PASSWORD)), 201);
        Res login = send(instance, "POST", API + "/auth/login", null, null,
                obj("email", email, "password", PASSWORD));
        assertStatus(login, 200);
        return login.json().path("accessToken").asText();
    }

    private static String createDiagram(Instance instance, String bearer, String title, String type) {
        Res res = send(instance, "POST", API + "/diagrams", bearer, null,
                obj("title", title, "diagramType", type));
        assertStatus(res, 201);
        return res.json().path("id").asText();
    }

    private static JsonNode updateDiagram(Instance instance, String bearer, String shareToken, String id,
                                          String title, String type, int version, JsonNode data, Boolean isPublic) {
        Res res = putDiagram(instance, bearer, shareToken, id, title, type, version, data, isPublic);
        assertStatus(res, 200);
        return res.json();
    }

    private static Res putDiagram(Instance instance, String bearer, String shareToken, String id,
                                  String title, String type, int version, JsonNode data, Boolean isPublic) {
        ObjectNode body = obj("title", title, "diagramType", type, "version", version);
        body.set("data", data);
        if (isPublic != null) {
            body.put("isPublic", isPublic);
        }
        return send(instance, "PUT", API + "/diagrams/" + id, bearer, shareToken, body);
    }

    private static String createVersion(Instance instance, String bearer, String id, String note) {
        Res res = send(instance, "POST", API + "/diagrams/" + id + "/versions", bearer, null, obj("note", note));
        assertStatus(res, 201);
        return res.json().path("id").asText();
    }

    private static JsonNode createShare(Instance instance, String bearer, String id, String role) {
        Res res = send(instance, "POST", API + "/diagrams/" + id + "/shares", bearer, null, obj("role", role));
        assertStatus(res, 201);
        return res.json();
    }

    private static void assertDiagramData(Instance instance, String id, String bearer, String shareToken,
                                          String marker, int expectedVersion) {
        Res res = send(instance, "GET", API + "/diagrams/" + id, bearer, shareToken, null);
        assertStatus(res, 200);
        assertThat(res.json().path("data")).isEqualTo(dataWith(marker));
        assertThat(res.json().path("version").asInt()).isEqualTo(expectedVersion);
    }

    private static void assertShareData(Instance instance, String shareToken, String marker,
                                        int expectedVersion, String expectedRole) {
        Res res = send(instance, "GET", API + "/shares/" + shareToken, null, null, null);
        assertStatus(res, 200);
        assertThat(res.json().path("data")).isEqualTo(dataWith(marker));
        assertThat(res.json().path("version").asInt()).isEqualTo(expectedVersion);
        assertThat(res.json().path("role").asText()).isEqualTo(expectedRole);
    }

    private static Res send(Instance instance, String method, String path,
                            String bearer, String shareToken, Object payload) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + instance.port() + path))
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "application/json");
            if (bearer != null) {
                builder.header("Authorization", "Bearer " + bearer);
            }
            if (shareToken != null) {
                builder.header("X-Share-Token", shareToken);
            }
            if (payload == null) {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                builder.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)));
            }
            HttpResponse<String> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new Res(response.statusCode(), response.body());
        } catch (Exception e) {
            throw new RuntimeException(method + " " + path + " failed", e);
        }
    }

    private static void assertStatus(Res res, int expected) {
        assertThat(res.status()).as("status, body=%s", res.body()).isEqualTo(expected);
    }

    private static ObjectNode obj(Object... kv) {
        ObjectNode node = JSON.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) {
            node.set((String) kv[i], JSON.valueToTree(kv[i + 1]));
        }
        return node;
    }

    private static JsonNode dataWith(String marker) {
        try {
            return JSON.readTree("{\"nodes\":[{\"id\":\"" + marker + "\",\"label\":\"" + marker
                    + "\"}],\"edges\":[]}");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private record Res(int status, String body) {
        JsonNode json() {
            try {
                return body == null || body.isBlank() ? JSON.missingNode() : JSON.readTree(body);
            } catch (Exception e) {
                throw new AssertionError("Not JSON: " + body, e);
            }
        }
    }

    private record Instance(ConfigurableApplicationContext context, int port) implements AutoCloseable {
        @Override
        public void close() {
            context.close();
        }
    }
}
