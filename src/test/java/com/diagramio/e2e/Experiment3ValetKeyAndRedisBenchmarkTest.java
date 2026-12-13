package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.diagramio.DiagramioApplication;
import com.diagramio.infrastructure.cache.CacheBackplane;
import com.diagramio.infrastructure.cache.ReadCache;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.persistence.EntityManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Thực nghiệm 3:
 * <ul>
 *   <li>Phần A: Tải sơ đồ ~1,9 MB trực tiếp qua Spring Boot so với offload qua Valet Key (MinIO Pre-signed URL)</li>
 *   <li>Phần B: Đọc nhiều instance sau gateway logic với {@code CACHE_MODE=disabled} vs {@code CACHE_MODE=redis}</li>
 * </ul>
 * Mặc định chạy nhanh trong CI (5 mẫu/10 mẫu cache); truyền {@code -Dexperiment3.samples=40 -Dexperiment3.concurrency=10
 * -Dexperiment3.cacheSamples=100 -Dexperiment3.outputDir=docs/performance/experiment3} để thu số đo đầy đủ.
 */
@Testcontainers
class Experiment3ValetKeyAndRedisBenchmarkTest {

    private static final String API = "/api/v1";
    private static final String PASSWORD = "Passw0rd!123";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine")
            .withExposedPorts(6379);

    @Container
    static final GenericContainer<?> minio = new GenericContainer<>("cgr.dev/chainguard/minio:latest")
            .withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER", "minioadmin")
            .withEnv("MINIO_ROOT_PASSWORD", "minioadmin")
            .withCommand("server", "/tmp/minio-data")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).forStatusCode(200));

    @Test
    void measureValetKeyOffloadAndMultiInstanceRedisCache() throws Exception {
        int samples = Integer.getInteger("experiment3.samples", 5);
        int concurrency = Integer.getInteger("experiment3.concurrency", 4);
        int cacheSamples = Integer.getInteger("experiment3.cacheSamples", 20);
        String outputDirProp = System.getProperty("experiment3.outputDir", "");

        String minioEndpoint = "http://" + minio.getHost() + ":" + minio.getMappedPort(9000);
        List<String> valetRows = new ArrayList<>();
        List<String> cacheRows = new ArrayList<>();

        // --- Part A: ~1.9 MB Payload Direct vs Valet Key ---
        try (Instance backend = startInstance("disabled", true, minioEndpoint, true, "exp3-a:", "exp3-a:inv")) {
            String ownerToken = registerAndLogin(backend, "exp3owner");
            String diagramId = createDiagram(backend, ownerToken, "Large Benchmark Diagram", "UML");
            ObjectNode largeData = buildLargeDiagramData(1_900_000);
            updateDiagram(backend, ownerToken, diagramId, "Large Benchmark Diagram", "UML", 1, largeData, true);

            // Warm up both endpoints so JIT and MinIO object seeding are ready before measurement.
            int warmup = Math.min(5, samples);
            for (int i = 0; i < warmup; i++) {
                HttpResponse<byte[]> directWarm = sendBytes("GET",
                        "http://127.0.0.1:" + backend.port() + API + "/diagrams/" + diagramId,
                        ownerToken, "identity");
                assertThat(directWarm.statusCode()).isEqualTo(200);
                DownloadStepResult valetWarm = downloadViaValetKey(backend, ownerToken, diagramId);
                assertThat(valetWarm.storageBytes()).isGreaterThan(1_800_000L);
            }

            ValetMetrics directSeq = runDirectDownload(backend, ownerToken, diagramId, samples, 1, "BACKEND_DIRECT_SEQ");
            ValetMetrics valetSeq = runValetDownload(backend, ownerToken, diagramId, samples, 1, "VALET_KEY_SEQ");
            ValetMetrics directConc = runDirectDownload(backend, ownerToken, diagramId, samples, concurrency,
                    "BACKEND_DIRECT_CONC_" + concurrency);
            ValetMetrics valetConc = runValetDownload(backend, ownerToken, diagramId, samples, concurrency,
                    "VALET_KEY_CONC_" + concurrency);

            assertThat(valetSeq.backendOffloadPct(directSeq)).isGreaterThan(99.0);
            assertThat(valetConc.backendOffloadPct(directConc)).isGreaterThan(99.0);

            valetRows.add("scenario,samples,concurrency,total_ms,rps,mean_ms,p50_ms,p95_ms,p99_ms,"
                    + "backend_bytes_total,storage_bytes_total,backend_server_cpu_ms,throughput_mb_s");
            for (ValetMetrics m : List.of(directSeq, valetSeq, directConc, valetConc)) {
                String line = m.toCsv();
                valetRows.add(line);
                System.out.printf(Locale.ROOT,
                        "EXP3_VALET scenario=%s samples=%d conc=%d rps=%.2f mean_ms=%.3f p50_ms=%.3f p95_ms=%.3f "
                                + "backend_bytes=%d storage_bytes=%d server_ms=%.2f mb_s=%.2f%n",
                        m.scenario(), m.samples(), m.concurrency(), m.rps(), m.meanMs(), m.p50Ms(), m.p95Ms(),
                        m.backendBytesTotal(), m.storageBytesTotal(), m.serverProcessingMs(), m.throughputMbPerSec());
            }
        }

        // --- Part B: Multi-Instance Cache (disabled vs redis) ---
        CacheMetrics disabledCache = runMultiInstanceCacheWorkload("disabled", false, cacheSamples);
        CacheMetrics redisCache = runMultiInstanceCacheWorkload("redis", true, cacheSamples);

        assertThat(redisCache.totalSql()).isLessThan((long) (disabledCache.totalSql() * 0.4));
        assertThat(redisCache.l2Hits()).isGreaterThan(0);

        cacheRows.add("mode,read_samples,write_invalidations,total_sql,l1_hits,l1_misses,l2_hits,l2_misses,"
                + "pub_sent,pub_recv,hit_rate_pct,rps,mean_ms,p50_ms,p95_ms");
        for (CacheMetrics m : List.of(disabledCache, redisCache)) {
            cacheRows.add(m.toCsv());
            System.out.printf(Locale.ROOT,
                    "EXP3_CACHE mode=%s reads=%d writes=%d sql=%d l1_hits=%d l2_hits=%d hit_rate=%.2f%% "
                            + "rps=%.2f mean_ms=%.3f p50_ms=%.3f p95_ms=%.3f pub_sent=%d pub_recv=%d%n",
                    m.mode(), m.readSamples(), m.writeInvalidations(), m.totalSql(),
                    m.l1Hits(), m.l2Hits(), m.hitRatePct(), m.rps(), m.meanMs(), m.p50Ms(), m.p95Ms(),
                    m.pubSent(), m.pubRecv());
        }

        if (!outputDirProp.isBlank()) {
            Path dir = Path.of(outputDirProp);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("valet-key-results.csv"), String.join("\n", valetRows) + "\n",
                    StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("redis-cache-results.csv"), String.join("\n", cacheRows) + "\n",
                    StandardCharsets.UTF_8);
            String env = String.format(Locale.ROOT,
                    "timestamp=%s%njava.version=%s%nos.name=%s%nos.arch=%s%navailableProcessors=%d%n"
                            + "samples=%d%nconcurrency=%d%ncacheSamples=%d%npostgres.image=%s%nredis.image=%s%nminio.image=%s%n",
                    Instant.now(), System.getProperty("java.version"), System.getProperty("os.name"),
                    System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors(),
                    samples, concurrency, cacheSamples,
                    postgres.getDockerImageName(), redis.getDockerImageName(), minio.getDockerImageName());
            Files.writeString(dir.resolve("environment.txt"), env, StandardCharsets.UTF_8);
        }
    }

    private ValetMetrics runDirectDownload(Instance backend, String bearer, String diagramId,
                                           int samples, int concurrency, String scenario) throws Exception {
        MeterRegistry registry = backend.context().getBean(MeterRegistry.class);
        double serverBeforeMs = httpServerTotalMs(registry);
        AtomicLong backendBytes = new AtomicLong();
        String url = "http://127.0.0.1:" + backend.port() + API + "/diagrams/" + diagramId;

        long startNs = System.nanoTime();
        long[] latenciesNs = executeMeasured(samples, concurrency, () -> {
            long t0 = System.nanoTime();
            HttpResponse<byte[]> res = sendBytes("GET", url, bearer, "identity");
            assertThat(res.statusCode()).isEqualTo(200);
            backendBytes.addAndGet(res.body().length);
            return System.nanoTime() - t0;
        });
        long totalNs = System.nanoTime() - startNs;
        double serverDeltaMs = Math.max(0.0, httpServerTotalMs(registry) - serverBeforeMs);
        return ValetMetrics.of(scenario, samples, concurrency, totalNs, latenciesNs,
                backendBytes.get(), 0L, serverDeltaMs);
    }

    private ValetMetrics runValetDownload(Instance backend, String bearer, String diagramId,
                                          int samples, int concurrency, String scenario) throws Exception {
        MeterRegistry registry = backend.context().getBean(MeterRegistry.class);
        double serverBeforeMs = httpServerTotalMs(registry);
        AtomicLong backendBytes = new AtomicLong();
        AtomicLong storageBytes = new AtomicLong();

        long startNs = System.nanoTime();
        long[] latenciesNs = executeMeasured(samples, concurrency, () -> {
            long t0 = System.nanoTime();
            DownloadStepResult step = downloadViaValetKey(backend, bearer, diagramId);
            backendBytes.addAndGet(step.backendBytes());
            storageBytes.addAndGet(step.storageBytes());
            return System.nanoTime() - t0;
        });
        long totalNs = System.nanoTime() - startNs;
        double serverDeltaMs = Math.max(0.0, httpServerTotalMs(registry) - serverBeforeMs);
        return ValetMetrics.of(scenario, samples, concurrency, totalNs, latenciesNs,
                backendBytes.get(), storageBytes.get(), serverDeltaMs);
    }

    private DownloadStepResult downloadViaValetKey(Instance backend, String bearer, String diagramId) throws Exception {
        HttpResponse<byte[]> urlRes = sendBytes("GET",
                "http://127.0.0.1:" + backend.port() + API + "/diagrams/" + diagramId + "/download-url?format=json",
                bearer, "identity");
        assertThat(urlRes.statusCode()).isEqualTo(200);
        String signedUrl = JSON.readTree(urlRes.body()).path("downloadUrl").asText();
        HttpResponse<byte[]> fileRes = sendBytes("GET", signedUrl, null, "identity");
        assertThat(fileRes.statusCode()).isEqualTo(200);
        return new DownloadStepResult(urlRes.body().length, fileRes.body().length);
    }

    private CacheMetrics runMultiInstanceCacheWorkload(String cacheMode, boolean withRedis,
                                                     int cacheSamples) throws Exception {
        String prefix = "bench-" + cacheMode + "-" + UUID.randomUUID().toString().substring(0, 6) + ":";
        try (Instance instanceA = startInstance(cacheMode, false, "", withRedis, prefix, prefix + "inv");
             Instance instanceB = startInstance(cacheMode, false, "", withRedis, prefix, prefix + "inv")) {

            String ownerToken = registerAndLogin(instanceA, "cache" + cacheMode);
            int datasetSize = 5;
            List<String> diagramIds = new ArrayList<>();
            List<String> shareTokens = new ArrayList<>();
            int[] versions = new int[datasetSize];

            for (int i = 0; i < datasetSize; i++) {
                String id = createDiagram(instanceA, ownerToken, "Cached Diagram " + i, "UML");
                ObjectNode data = buildLargeDiagramData(16_384);
                updateDiagram(instanceA, ownerToken, id, "Cached Diagram " + i, "UML", 1, data, true);
                versions[i] = 2;
                diagramIds.add(id);
                shareTokens.add(createShare(instanceA, ownerToken, id, "view").path("shareToken").asText());
            }

            // Short warm-up pass before clearing SQL statistics.
            for (int i = 0; i < datasetSize; i++) {
                assertThat(sendBytes("GET", "http://127.0.0.1:" + instanceA.port() + API + "/diagrams/" + diagramIds.get(i),
                        null, null).statusCode()).isEqualTo(200);
                assertThat(sendBytes("GET", "http://127.0.0.1:" + instanceB.port() + API + "/shares/" + shareTokens.get(i),
                        null, null).statusCode()).isEqualTo(200);
            }

            Statistics statsA = stats(instanceA);
            Statistics statsB = stats(instanceB);
            statsA.clear();
            statsB.clear();
            ReadCache cacheA = instanceA.context().getBean(ReadCache.class);
            ReadCache cacheB = instanceB.context().getBean(ReadCache.class);
            CacheStats aL1Before = cacheA.diagramStats().plus(cacheA.shareStats());
            CacheStats bL1Before = cacheB.diagramStats().plus(cacheB.shareStats());
            CacheBackplane.BackplaneStats aL2Before = cacheA.backplaneStats();
            CacheBackplane.BackplaneStats bL2Before = cacheB.backplaneStats();

            int writes = 0;
            long[] latenciesNs = new long[cacheSamples];
            long startNs = System.nanoTime();
            for (int i = 0; i < cacheSamples; i++) {
                int slot = i % datasetSize;
                Instance target = (i % 2 == 0) ? instanceB : instanceA;
                long t0 = System.nanoTime();
                if (i % 3 == 0) {
                    HttpResponse<byte[]> r = sendBytes("GET",
                            "http://127.0.0.1:" + target.port() + API + "/shares/" + shareTokens.get(slot),
                            null, null);
                    assertThat(r.statusCode()).isEqualTo(200);
                } else {
                    HttpResponse<byte[]> r = sendBytes("GET",
                            "http://127.0.0.1:" + target.port() + API + "/diagrams/" + diagramIds.get(slot),
                            null, null);
                    assertThat(r.statusCode()).isEqualTo(200);
                }
                latenciesNs[i] = System.nanoTime() - t0;

                // Every 25 reads trigger one write on A to measure live cross-instance invalidation too.
                if (i > 0 && i % 25 == 0) {
                    ObjectNode updatedData = buildLargeDiagramData(16_384);
                    updateDiagram(instanceA, ownerToken, diagramIds.get(slot), "Cached Diagram " + slot,
                            "UML", versions[slot], updatedData, true);
                    versions[slot]++;
                    writes++;
                }
            }
            long totalNs = System.nanoTime() - startNs;
            if (withRedis) {
                Thread.sleep(100); // allow final Pub/Sub counter delivery
            }

            long totalSql = statsA.getPrepareStatementCount() + statsB.getPrepareStatementCount();
            long l1Hits = (cacheA.diagramStats().hitCount() + cacheA.shareStats().hitCount() - aL1Before.hitCount())
                    + (cacheB.diagramStats().hitCount() + cacheB.shareStats().hitCount() - bL1Before.hitCount());
            long l1Misses = (cacheA.diagramStats().missCount() + cacheA.shareStats().missCount() - aL1Before.missCount())
                    + (cacheB.diagramStats().missCount() + cacheB.shareStats().missCount() - bL1Before.missCount());
            CacheBackplane.BackplaneStats aL2After = cacheA.backplaneStats();
            CacheBackplane.BackplaneStats bL2After = cacheB.backplaneStats();
            long l2Hits = (aL2After.l2Hits() - aL2Before.l2Hits()) + (bL2After.l2Hits() - bL2Before.l2Hits());
            long l2Misses = (aL2After.l2Misses() - aL2Before.l2Misses()) + (bL2After.l2Misses() - bL2Before.l2Misses());
            long pubSent = (aL2After.invalidationsPublished() - aL2Before.invalidationsPublished())
                    + (bL2After.invalidationsPublished() - bL2Before.invalidationsPublished());
            long pubRecv = (aL2After.invalidationsReceived() - aL2Before.invalidationsReceived())
                    + (bL2After.invalidationsReceived() - bL2Before.invalidationsReceived());

            return CacheMetrics.of(cacheMode, cacheSamples, writes, totalNs, latenciesNs, totalSql,
                    l1Hits, l1Misses, l2Hits, l2Misses, pubSent, pubRecv);
        }
    }

    private static long[] executeMeasured(int samples, int concurrency, Callable<Long> task) throws Exception {
        long[] latencies = new long[samples];
        if (concurrency <= 1) {
            for (int i = 0; i < samples; i++) {
                latencies[i] = task.call();
            }
            return latencies;
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(concurrency)) {
            List<Future<Long>> futures = new ArrayList<>(samples);
            for (int i = 0; i < samples; i++) {
                futures.add(pool.submit(task));
            }
            for (int i = 0; i < samples; i++) {
                latencies[i] = futures.get(i).get();
            }
        }
        return latencies;
    }

    private static Instance startInstance(String cacheMode, boolean minioEnabled, String minioEndpoint,
                                          boolean withRedis, String prefix, String channel) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.datasource.hikari.maximum-pool-size=10",
                "--spring.flyway.enabled=true",
                "--spring.jpa.properties.hibernate.generate_statistics=true",
                "--logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
                "--spring.jmx.enabled=false",
                "--jwt.secret=experiment3-shared-jwt-secret-at-least-32-chars",
                "--cache.mode=" + cacheMode,
                "--cache.diagram-ttl=5m",
                "--cache.share-ttl=5m",
                "--cache.redis-key-prefix=" + prefix,
                "--cache.redis-channel=" + channel,
                "--storage.minio.enabled=" + minioEnabled,
                "--rate-limit.auth.max-requests=10000",
                "--sample-account.action=keep",
                "--spring.main.banner-mode=off"
        ));
        if (minioEnabled) {
            args.add("--storage.minio.endpoint=" + minioEndpoint);
            args.add("--storage.minio.public-endpoint=" + minioEndpoint);
            args.add("--storage.minio.access-key=minioadmin");
            args.add("--storage.minio.secret-key=minioadmin");
            args.add("--storage.minio.bucket=diagramio-exp3-exports");
        }
        if (withRedis) {
            args.add("--spring.data.redis.host=" + redis.getHost());
            args.add("--spring.data.redis.port=" + redis.getMappedPort(6379));
        }
        ConfigurableApplicationContext context = new SpringApplicationBuilder(DiagramioApplication.class)
                .web(WebApplicationType.SERVLET)
                .registerShutdownHook(false)
                .run(args.toArray(String[]::new));
        int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        return new Instance(context, port);
    }

    private static double httpServerTotalMs(MeterRegistry registry) {
        double total = 0.0;
        for (Timer timer : registry.find("http.server.requests").timers()) {
            total += timer.totalTime(TimeUnit.MILLISECONDS);
        }
        return total;
    }

    private static Statistics stats(Instance instance) {
        return instance.context().getBean(EntityManagerFactory.class)
                .unwrap(SessionFactory.class).getStatistics();
    }

    private static ObjectNode buildLargeDiagramData(int targetBytes) {
        ObjectNode root = JSON.createObjectNode();
        ArrayNode nodes = root.putArray("nodes");
        root.putArray("edges");
        String chunk = "node-attribute-payload-0123456789abcdef-".repeat(200); // ~8 KiB
        int estimated = 32;
        int idx = 0;
        while (estimated + chunk.length() + 40 < targetBytes) {
            ObjectNode node = nodes.addObject();
            node.put("id", "n" + idx);
            node.put("label", chunk);
            node.put("x", (idx % 10) * 180);
            node.put("y", (idx / 10) * 90);
            estimated += chunk.length() + 50;
            idx++;
        }
        return root;
    }

    private static String registerAndLogin(Instance instance, String prefix) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String username = prefix + suffix;
        String email = username + "@exp3.test";
        HttpResponse<byte[]> reg = sendJson("POST", "http://127.0.0.1:" + instance.port() + API + "/auth/register",
                null, obj("username", username, "email", email, "password", PASSWORD));
        assertThat(reg.statusCode()).isEqualTo(201);
        HttpResponse<byte[]> login = sendJson("POST", "http://127.0.0.1:" + instance.port() + API + "/auth/login",
                null, obj("email", email, "password", PASSWORD));
        assertThat(login.statusCode()).isEqualTo(200);
        return JSON.readTree(login.body()).path("accessToken").asText();
    }

    private static String createDiagram(Instance instance, String bearer, String title, String type) throws Exception {
        HttpResponse<byte[]> res = sendJson("POST", "http://127.0.0.1:" + instance.port() + API + "/diagrams",
                bearer, obj("title", title, "diagramType", type));
        assertThat(res.statusCode()).isEqualTo(201);
        return JSON.readTree(res.body()).path("id").asText();
    }

    private static void updateDiagram(Instance instance, String bearer, String id, String title, String type,
                                      int version, ObjectNode data, boolean isPublic) throws Exception {
        ObjectNode body = obj("title", title, "diagramType", type, "version", version, "isPublic", isPublic);
        body.set("data", data);
        HttpResponse<byte[]> res = sendJson("PUT", "http://127.0.0.1:" + instance.port() + API + "/diagrams/" + id,
                bearer, body);
        assertThat(res.statusCode()).isEqualTo(200);
    }

    private static JsonNode createShare(Instance instance, String bearer, String id, String role) throws Exception {
        HttpResponse<byte[]> res = sendJson("POST",
                "http://127.0.0.1:" + instance.port() + API + "/diagrams/" + id + "/shares",
                bearer, obj("role", role));
        assertThat(res.statusCode()).isEqualTo(201);
        return JSON.readTree(res.body());
    }

    private static HttpResponse<byte[]> sendJson(String method, String url, String bearer, Object payload)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json");
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        builder.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)));
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpResponse<byte[]> sendBytes(String method, String url, String bearer, String acceptEncoding)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        if (acceptEncoding != null) {
            builder.header("Accept-Encoding", acceptEncoding);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static ObjectNode obj(Object... kv) {
        ObjectNode node = JSON.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) {
            node.set((String) kv[i], JSON.valueToTree(kv[i + 1]));
        }
        return node;
    }

    private static double percentileMs(long[] sortedNs, double p) {
        int idx = Math.min(sortedNs.length - 1, Math.max(0, (int) Math.ceil(sortedNs.length * p) - 1));
        return sortedNs[idx] / 1_000_000.0;
    }

    private record DownloadStepResult(long backendBytes, long storageBytes) {}

    private record ValetMetrics(String scenario, int samples, int concurrency, double totalMs, double rps,
                                double meanMs, double p50Ms, double p95Ms, double p99Ms,
                                long backendBytesTotal, long storageBytesTotal, double serverProcessingMs,
                                double throughputMbPerSec) {
        static ValetMetrics of(String scenario, int samples, int concurrency, long totalNs, long[] latenciesNs,
                               long backendBytesTotal, long storageBytesTotal, double serverProcessingMs) {
            Arrays.sort(latenciesNs);
            double totalMs = totalNs / 1_000_000.0;
            double totalSec = totalNs / 1_000_000_000.0;
            double rps = samples / totalSec;
            double meanMs = Arrays.stream(latenciesNs).average().orElse(0.0) / 1_000_000.0;
            double mbTotal = (backendBytesTotal + storageBytesTotal) / (1024.0 * 1024.0);
            return new ValetMetrics(scenario, samples, concurrency, totalMs, rps, meanMs,
                    percentileMs(latenciesNs, 0.50), percentileMs(latenciesNs, 0.95), percentileMs(latenciesNs, 0.99),
                    backendBytesTotal, storageBytesTotal, serverProcessingMs, mbTotal / totalSec);
        }

        double backendOffloadPct(ValetMetrics baseline) {
            return (1.0 - ((double) backendBytesTotal / baseline.backendBytesTotal)) * 100.0;
        }

        String toCsv() {
            return String.format(Locale.ROOT, "%s,%d,%d,%.3f,%.2f,%.3f,%.3f,%.3f,%.3f,%d,%d,%.3f,%.2f",
                    scenario, samples, concurrency, totalMs, rps, meanMs, p50Ms, p95Ms, p99Ms,
                    backendBytesTotal, storageBytesTotal, serverProcessingMs, throughputMbPerSec);
        }
    }

    private record CacheMetrics(String mode, int readSamples, int writeInvalidations, long totalSql,
                                long l1Hits, long l1Misses, long l2Hits, long l2Misses,
                                long pubSent, long pubRecv, double hitRatePct,
                                double rps, double meanMs, double p50Ms, double p95Ms) {
        static CacheMetrics of(String mode, int readSamples, int writeInvalidations, long totalNs, long[] latenciesNs,
                               long totalSql, long l1Hits, long l1Misses, long l2Hits, long l2Misses,
                               long pubSent, long pubRecv) {
            Arrays.sort(latenciesNs);
            double rps = readSamples / (totalNs / 1_000_000_000.0);
            double meanMs = Arrays.stream(latenciesNs).average().orElse(0.0) / 1_000_000.0;
            double hitRatePct = (l1Hits + l2Hits) * 100.0 / Math.max(1, l1Hits + l1Misses);
            return new CacheMetrics(mode, readSamples, writeInvalidations, totalSql, l1Hits, l1Misses,
                    l2Hits, l2Misses, pubSent, pubRecv, hitRatePct, rps, meanMs,
                    percentileMs(latenciesNs, 0.50), percentileMs(latenciesNs, 0.95));
        }

        String toCsv() {
            return String.format(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.2f,%.2f,%.3f,%.3f,%.3f",
                    mode, readSamples, writeInvalidations, totalSql, l1Hits, l1Misses,
                    l2Hits, l2Misses, pubSent, pubRecv, hitRatePct, rps, meanMs, p50Ms, p95Ms);
        }
    }

    private record Instance(ConfigurableApplicationContext context, int port) implements AutoCloseable {
        @Override
        public void close() {
            context.close();
        }
    }
}
