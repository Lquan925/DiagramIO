package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.diagramio.DiagramioApplication;
import com.diagramio.infrastructure.cache.ReadCache;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManagerFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Kiểm thử hai instance Spring Boot độc lập dùng chung PostgreSQL + Redis (CACHE_MODE=redis):
 * chứng minh hit L2 không truy vấn DB trên instance B, đồng bộ invalidation qua Pub/Sub,
 * cô lập phạm vi xóa cache và fail-open về PostgreSQL khi Redis ngừng hoạt động.
 */
@Testcontainers
class MultiInstanceRedisCacheE2eTest {

    private static final String API = "/api/v1";
    private static final String PASSWORD = "Passw0rd!123";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine")
            .withExposedPorts(6379);

    @Test
    void redisBackplaneSharesWarmReadsAndSynchronizesInvalidationsAcrossInstances() throws Exception {
        String prefix = "e2e-redis-" + UUID.randomUUID().toString().substring(0, 8) + ":";
        String channel = prefix + "invalidation";
        try (Instance instanceA = startInstance(redis.getHost(), redis.getMappedPort(6379), true, prefix, channel);
             Instance instanceB = startInstance(redis.getHost(), redis.getMappedPort(6379), false, prefix, channel)) {

            String ownerToken = registerAndLogin(instanceA, "redisowner");
            String id = createDiagram(instanceA, ownerToken, "Distributed Cache UML", "UML");
            JsonNode v1State = updateDiagram(instanceA, ownerToken, null, id, "Distributed Cache UML", "UML",
                    1, dataWith("v1"), true);
            String versionId = createVersion(instanceA, ownerToken, id, "Snapshot v1");
            updateDiagram(instanceA, ownerToken, null, id, "Distributed Cache UML", "UML",
                    2, dataWith("v2"), true);

            JsonNode editShare = createShare(instanceA, ownerToken, id, "edit");
            JsonNode keepShare = createShare(instanceA, ownerToken, id, "view");
            JsonNode expiredShare = createShare(instanceA, ownerToken, id, "view");

            String editShareId = editShare.path("id").asText();
            String editToken = editShare.path("shareToken").asText();
            String keepToken = keepShare.path("shareToken").asText();
            String expiredToken = expiredShare.path("shareToken").asText();

            // Warm Instance A (populates L1 A + L2 Redis) and read on Instance B with cold L1.
            assertDiagramData(instanceA, id, ownerToken, null, "v2", 3);
            assertShareData(instanceA, editToken, "v2", 3, "edit");
            assertShareData(instanceA, keepToken, "v2", 3, "view");

            Statistics statsB = stats(instanceB);
            ReadCache cacheB = instanceB.context().getBean(ReadCache.class);
            long initialL2HitsB = cacheB.backplaneStats().l2Hits();
            statsB.clear();

            assertDiagramData(instanceB, id, null, null, "v2", 3);
            assertShareData(instanceB, editToken, "v2", 3, "edit");
            assertShareData(instanceB, keepToken, "v2", 3, "view");

            // Instance B served both diagram and shares directly from Redis L2 without hitting PostgreSQL.
            assertThat(statsB.getPrepareStatementCount()).isZero();
            assertThat(cacheB.backplaneStats().l2Hits()).isGreaterThanOrEqualTo(initialL2HitsB + 3);

            // Update on A -> Pub/Sub evicts B's L1 & deletes L2 -> B sees v3 promptly.
            JsonNode v3 = updateDiagram(instanceA, null, editToken, id, "Distributed Cache UML", "UML",
                    3, dataWith("v3"), null);
            awaitTrue(() -> get(instanceB, API + "/diagrams/" + id, null, null).json().path("version").asInt() == 4);
            assertThat(v3.path("version").asInt()).isEqualTo(4);
            assertDiagramData(instanceB, id, ownerToken, null, "v3", 4);

            // Restore on A with expectedVersion -> B sees restored v1 promptly.
            Res restored = send(instanceA, "POST", API + "/diagrams/" + id + "/versions/" + versionId + "/restore",
                    null, editToken, obj("expectedVersion", 4));
            assertStatus(restored, 200);
            int restoredVersion = restored.json().path("version").asInt();
            awaitTrue(() -> get(instanceB, API + "/diagrams/" + id, null, null).json().path("version").asInt() == restoredVersion);
            assertDiagramData(instanceB, id, null, keepToken, "v1", restoredVersion);

            // Privatize on A -> B returns 401 for anonymous caller promptly.
            updateDiagram(instanceA, ownerToken, null, id, "Distributed Cache UML", "UML",
                    restoredVersion, dataWith("v1"), false);
            awaitTrue(() -> get(instanceB, API + "/diagrams/" + id, null, null).status() == 401);

            // Downgrade edit -> view on A -> B rejects edit and reflects view role promptly.
            assertStatus(send(instanceA, "PATCH", API + "/diagrams/" + id + "/shares/" + editShareId,
                    ownerToken, null, obj("role", "view")), 200);
            awaitTrue(() -> get(instanceB, API + "/shares/" + editToken, null, null)
                    .json().path("role").asText().equals("view"));
            assertStatus(send(instanceA, "PUT", API + "/diagrams/" + id, null, editToken,
                    obj("title", "No", "diagramType", "UML", "version", restoredVersion + 1, "data", dataWith("no"))), 403);

            // Scoped share revocation: revoke editShare on A -> B rejects editToken, BUT keepToken stays warm (0 SQL)!
            assertStatus(send(instanceA, "DELETE", API + "/diagrams/" + id + "/shares/" + editShareId,
                    ownerToken, null, null), 204);
            awaitTrue(() -> get(instanceB, API + "/shares/" + editToken, null, null).status() == 404);
            assertStatus(get(instanceB, API + "/diagrams/" + id, null, editToken), 401);

            statsB.clear();
            assertShareData(instanceB, keepToken, "v1", restoredVersion + 1, "view");
            assertDiagramData(instanceB, id, null, keepToken, "v1", restoredVersion + 1);
            assertThat(statsB.getPrepareStatementCount()).isZero();

            // Expired share token is rejected by UTC clock on B.
            JdbcTemplate jdbc = instanceA.context().getBean(JdbcTemplate.class);
            jdbc.update("update diagram_shares set expires_at = ? where id = ?",
                    Timestamp.from(Instant.now().minusSeconds(60)), UUID.fromString(expiredShare.path("id").asText()));
            assertStatus(get(instanceB, API + "/shares/" + expiredToken, null, null), 404);
            assertStatus(get(instanceB, API + "/diagrams/" + id, null, expiredToken), 401);

            // Delete diagram on A -> B returns 404 for diagram and remaining share link.
            assertStatus(send(instanceA, "DELETE", API + "/diagrams/" + id, ownerToken, null, null), 204);
            awaitTrue(() -> get(instanceB, API + "/diagrams/" + id, ownerToken, null).status() == 404);
            assertStatus(get(instanceB, API + "/shares/" + keepToken, null, null), 404);
            assertThat(v1State.path("version").asInt()).isEqualTo(2);
        }
    }

    @Test
    void redisCacheFailsOpenToPostgresWhenRedisBecomesUnreachable() throws Exception {
        try (GenericContainer<?> disposableRedis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379)) {
            disposableRedis.start();
            String prefix = "failopen-" + UUID.randomUUID().toString().substring(0, 8) + ":";
            try (Instance app = startInstance(disposableRedis.getHost(), disposableRedis.getMappedPort(6379),
                    true, prefix, prefix + "invalidation")) {
                String token = registerAndLogin(app, "failopenuser");
                String id = createDiagram(app, token, "Resilient Diagram", "ERD");
                assertDiagramData(app, id, token, null, null, 1);

                // Stop Redis mid-flight to verify graceful fallback to PostgreSQL.
                disposableRedis.stop();

                JsonNode updated = updateDiagram(app, token, null, id, "After Redis Outage", "ERD",
                        1, dataWith("post-outage"), false);
                assertThat(updated.path("version").asInt()).isEqualTo(2);
                assertDiagramData(app, id, token, null, "post-outage", 2);

                ReadCache cache = app.context().getBean(ReadCache.class);
                assertThat(cache.isDistributedHealthy()).isFalse();
                assertThat(cache.backplaneStats().fallbacks()).isGreaterThan(0);
            }
        }
    }

    private static Instance startInstance(String redisHost, int redisPort, boolean runFlyway,
                                          String prefix, String channel) {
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
                        "--spring.jpa.properties.hibernate.generate_statistics=true",
                        "--logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
                        "--spring.jmx.enabled=false",
                        "--jwt.secret=multi-instance-redis-shared-secret-32chars",
                        "--cache.mode=redis",
                        "--cache.diagram-ttl=5m",
                        "--cache.share-ttl=5m",
                        "--cache.redis-key-prefix=" + prefix,
                        "--cache.redis-channel=" + channel,
                        "--spring.data.redis.host=" + redisHost,
                        "--spring.data.redis.port=" + redisPort,
                        "--spring.data.redis.timeout=500ms",
                        "--rate-limit.auth.max-requests=10000",
                        "--sample-account.action=keep",
                        "--spring.main.banner-mode=off"
                );
        int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        return new Instance(context, port);
    }

    private static Statistics stats(Instance instance) {
        return instance.context().getBean(EntityManagerFactory.class)
                .unwrap(SessionFactory.class).getStatistics();
    }

    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).as("condition did not become true within 3s").isTrue();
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
        Res res = send(instance, "POST", API + "/diagrams", bearer, null, obj("title", title, "diagramType", type));
        assertStatus(res, 201);
        return res.json().path("id").asText();
    }

    private static JsonNode updateDiagram(Instance instance, String bearer, String shareToken, String id,
                                          String title, String type, int version, JsonNode data, Boolean isPublic) {
        ObjectNode body = obj("title", title, "diagramType", type, "version", version);
        body.set("data", data);
        if (isPublic != null) {
            body.put("isPublic", isPublic);
        }
        Res res = send(instance, "PUT", API + "/diagrams/" + id, bearer, shareToken, body);
        assertStatus(res, 200);
        return res.json();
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
        Res res = get(instance, API + "/diagrams/" + id, bearer, shareToken);
        assertStatus(res, 200);
        if (marker != null) {
            assertThat(res.json().path("data")).isEqualTo(dataWith(marker));
        }
        assertThat(res.json().path("version").asInt()).isEqualTo(expectedVersion);
    }

    private static void assertShareData(Instance instance, String shareToken, String marker,
                                        int expectedVersion, String expectedRole) {
        Res res = get(instance, API + "/shares/" + shareToken, null, null);
        assertStatus(res, 200);
        assertThat(res.json().path("data")).isEqualTo(dataWith(marker));
        assertThat(res.json().path("version").asInt()).isEqualTo(expectedVersion);
        assertThat(res.json().path("role").asText()).isEqualTo(expectedRole);
    }

    private static Res get(Instance instance, String path, String bearer, String shareToken) {
        return send(instance, "GET", path, bearer, shareToken, null);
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
