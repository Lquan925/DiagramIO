package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.diagramio.DiagramioApplication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Thực nghiệm 1 (Mốc 4 — CQRS, Index Table V8 và PostgreSQL Primary/Replica Streaming Replication):
 * <ul>
 *   <li>Phần A: So sánh bảng chỉ mục mỏng {@code diagram_index} (V8 covering/GIN index) với bảng gốc {@code diagrams}
 *       (chứa cột JSONB {@code data} lớn) qua các kịch bản offset + cursor + filter + tìm kiếm {@code pg_trgm}.</li>
 *   <li>Phần B: So sánh triển khai Single-Primary với CQRS Command/Query + PostgreSQL Read Replica thật
 *       (streaming replication), đo tỷ lệ offload truy vấn đọc sang Replica, độ trễ đọc dưới tải ghi nền,
 *       và kiểm chứng {@code X-Read-Preference: primary} (read-your-own-writes).</li>
 * </ul>
 * Mặc định chạy nhanh trong CI ({@code rows=1000, samples=5, readSamples=24}); truyền
 * {@code -Dexperiment1.rows=50000 -Dexperiment1.samples=30 -Dexperiment1.readSamples=120 -Dexperiment1.concurrency=8
 * -Dexperiment1.outputDir=docs/performance/experiment1} để thu bộ số liệu đầy đủ.
 */
@Testcontainers(disabledWithoutDocker = true)
class Experiment1CqrsIndexTableReplicaBenchmarkTest {

    private static final String API = "/api/v1";
    private static final String PASSWORD = "Passw0rd!123";
    private static final String DB_NAME = "diagram_exp1";
    private static final String DB_USER = "diagram";
    private static final String DB_PASS = "diagram_exp1_pass";
    private static final String REPL_USER = "replicator";
    private static final String REPL_PASS = "repl_exp1_pass";
    private static final int PAGE_SIZE = 20;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private static Network network;
    private static PostgreSQLContainer<?> postgresPrimary;
    private static GenericContainer<?> postgresReplica;

    private record CursorAnchor(OffsetDateTime updatedAt, UUID id) {}

    private record ExplainStats(double execTimeMs, long sharedHits, long sharedReads,
                                long heapFetches, String scanSummary, String fullPlan) {}

    private record IndexBenchRow(String scenario, String mode, String table, int rowsReturned,
                                 double meanMs, double medianMs, double p95Ms, double qps,
                                 double pgExecMs, long sharedHits, long sharedReads,
                                 long heapFetches, String scanSummary) {}

    private record ReplicaBenchRow(String architecture, int readSamples, int writeCount, int concurrency,
                                   double rps, double meanMs, double p50Ms, double p95Ms,
                                   long primaryReadConnections, long replicaReadConnections,
                                   double replicaOffloadPct, long primaryXactDelta, long replicaXactDelta) {}

    private record LoadLevelRow(String architecture, int users, int durationSec,
                                long totalRequests, long readRequests, long writeRequests, long errors,
                                double totalRps, double readRps, double writeRps,
                                double readP50Ms, double readP95Ms, double readP99Ms,
                                double writeP50Ms, double writeP95Ms,
                                double replicaOffloadPct) {}

    @BeforeAll
    static void startPrimaryAndReplica() {
        network = Network.newNetwork();

        Path initPrimaryScript = Path.of("deploy/multi-instance/postgres/init-primary.sh").toAbsolutePath();
        Path startReplicaScript = Path.of("deploy/multi-instance/postgres/start-replica.sh").toAbsolutePath();

        postgresPrimary = new PostgreSQLContainer<>("postgres:15-alpine")
                .withNetwork(network)
                .withNetworkAliases("postgres-primary")
                .withDatabaseName(DB_NAME)
                .withUsername(DB_USER)
                .withPassword(DB_PASS)
                .withEnv("POSTGRES_REPLICATION_USER", REPL_USER)
                .withEnv("POSTGRES_REPLICATION_PASSWORD", REPL_PASS)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(initPrimaryScript, 0755),
                        "/docker-entrypoint-initdb.d/01-init-replication.sh")
                .withCommand(
                        "postgres",
                        "-c", "max_connections=100",
                        "-c", "wal_level=replica",
                        "-c", "max_wal_senders=10",
                        "-c", "max_replication_slots=10",
                        "-c", "hot_standby=on",
                        "-c", "wal_keep_size=256MB");
        postgresPrimary.start();

        postgresReplica = new GenericContainer<>("postgres:15-alpine")
                .withNetwork(network)
                .withNetworkAliases("postgres-replica")
                .withExposedPorts(5432)
                .withEnv("POSTGRES_DB", DB_NAME)
                .withEnv("POSTGRES_USER", DB_USER)
                .withEnv("POSTGRES_PASSWORD", DB_PASS)
                .withEnv("POSTGRES_PRIMARY_HOST", "postgres-primary")
                .withEnv("POSTGRES_PRIMARY_PORT", "5432")
                .withEnv("POSTGRES_REPLICATION_USER", REPL_USER)
                .withEnv("POSTGRES_REPLICATION_PASSWORD", REPL_PASS)
                .withEnv("POSTGRES_MAX_CONNECTIONS", "100")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(startReplicaScript, 0755),
                        "/usr/local/bin/start-replica.sh")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/sh", "/usr/local/bin/start-replica.sh"))
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(90)));
        postgresReplica.start();

        waitUntilReplicaInRecovery();
    }

    @AfterAll
    static void stopContainers() {
        if (postgresReplica != null) {
            postgresReplica.stop();
        }
        if (postgresPrimary != null) {
            postgresPrimary.stop();
        }
        if (network != null) {
            network.close();
        }
    }

    @Test
    void measureIndexTableAndCqrsPrimaryReplicaOffload() throws Exception {
        int rows = Integer.getInteger("experiment1.rows", 1000);
        int samples = Integer.getInteger("experiment1.samples", 5);
        int readSamples = Integer.getInteger("experiment1.readSamples", 24);
        int concurrency = Integer.getInteger("experiment1.concurrency", 4);
        int loadDurationSec = Integer.getInteger("experiment1.loadDurationSec", 0);
        String outputDirProp = System.getProperty("experiment1.outputDir", "");

        String replicaJdbcUrl = "jdbc:postgresql://" + postgresReplica.getHost() + ":"
                + postgresReplica.getMappedPort(5432) + "/" + DB_NAME;

        // Xác nhận Streaming Replication hoạt động thật (Primary đọc/ghi, Replica ở chế độ hot standby)
        assertThat(queryBoolean(postgresPrimary.getJdbcUrl(), "SELECT pg_is_in_recovery()")).isFalse();
        assertThat(queryBoolean(replicaJdbcUrl, "SELECT pg_is_in_recovery()")).isTrue();

        // Chạy Phần B trước Phần A để tránh hàng trăm MB WAL từ việc seed 50.000 dòng ở Phần A
        // làm trễ replay trên Read Replica trong lúc đo định tuyến CQRS.
        // --- Phần B: Single-Primary vs CQRS Command/Query + Primary/Replica Routing ---
        List<ReplicaBenchRow> replicaRows = new ArrayList<>();
        List<LoadLevelRow> loadLevelRows = new ArrayList<>();
        runPartBCqrsReplicaBenchmark(replicaJdbcUrl, readSamples, concurrency, loadDurationSec, replicaRows, loadLevelRows);

        // --- Phần A: Index Table (V8 diagram_index) vs Bảng gốc (V6 diagrams) ---
        List<IndexBenchRow> indexRows = new ArrayList<>();
        List<String> sizeCsvRows = new ArrayList<>();
        StringBuilder explainLog = new StringBuilder();
        runPartAIndexTableBenchmark(rows, samples, indexRows, sizeCsvRows, explainLog);

        assertThat(indexRows).isNotEmpty();
        assertThat(replicaRows).hasSize(2);
        ReplicaBenchRow cqrsRow = replicaRows.get(1);
        assertThat(cqrsRow.replicaReadConnections()).isGreaterThan(0L);
        assertThat(cqrsRow.replicaOffloadPct()).isGreaterThanOrEqualTo(90.0);
        if (!loadLevelRows.isEmpty()) {
            for (LoadLevelRow row : loadLevelRows) {
                assertThat(row.errors()).as("No HTTP errors expected for %s %d users", row.architecture(), row.users()).isZero();
                assertThat(row.readRequests()).isGreaterThan(0L);
            }
        }

        if (!outputDirProp.isBlank()) {
            Path outDir = Path.of(outputDirProp);
            Files.createDirectories(outDir);
            writeIndexTableCsv(outDir.resolve("index-table-results.csv"), indexRows);
            writeTableSizesCsv(outDir.resolve("table-sizes.csv"), sizeCsvRows);
            writeReplicaRoutingCsv(outDir.resolve("cqrs-replica-results.csv"), replicaRows);
            if (!loadLevelRows.isEmpty()) {
                writeLoadLevelsCsv(outDir.resolve("load-levels-results.csv"), loadLevelRows);
            }
            Files.writeString(outDir.resolve("explain-plans.txt"), explainLog.toString(), StandardCharsets.UTF_8);
            writeEnvironment(outDir.resolve("environment.txt"), rows, samples, readSamples, concurrency, replicaJdbcUrl);
        }
    }

    // ------------------------------------------------------------------ Part A: V8 Index Table vs V6 Diagrams

    private void runPartAIndexTableBenchmark(int rows,
                                             int samples,
                                             List<IndexBenchRow> results,
                                             List<String> sizeCsvRows,
                                             StringBuilder explainLog) throws Exception {
        String schema = "exp1_index_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Flyway.configure()
                .dataSource(postgresPrimary.getJdbcUrl(), DB_USER, DB_PASS)
                .defaultSchema(schema)
                .target("8")
                .load()
                .migrate();

        UUID owner1 = UUID.nameUUIDFromBytes("owner1".getBytes(StandardCharsets.UTF_8));
        try (Connection conn = DriverManager.getConnection(postgresPrimary.getJdbcUrl(), DB_USER, DB_PASS);
             Statement st = conn.createStatement()) {
            st.execute("SET search_path TO " + schema + ", public");

            // Seed 100 owners; owner1 sở hữu 20% sơ đồ, 10% public, 1% khớp từ khóa 'Needle', payload JSONB ~8 KiB
            st.execute("""
                    INSERT INTO users (id, username, email, password_hash)
                    SELECT md5('exp1_owner_' || g)::uuid, 'exp1_u_' || g, 'exp1_u_' || g || '@bench.test', 'unused'
                    FROM generate_series(1, 100) g
                    """);
            st.execute("INSERT INTO users (id, username, email, password_hash) VALUES ('" + owner1
                    + "', 'exp1_owner1', 'exp1_owner1@bench.test', 'unused') ON CONFLICT DO NOTHING");

            String largePayload = "{\"nodes\":[{\"id\":\"n1\",\"label\":\"" + "x".repeat(8192) + "\"}],\"edges\":[]}";
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO diagrams (id, title, diagram_type, data, version, is_public, owner_id, updated_by, created_at, updated_at)
                    SELECT
                        md5('exp1_diag_' || g)::uuid,
                        CASE WHEN g % 100 = 0 THEN 'Order Needle Flow #' || g ELSE 'Architecture Diagram #' || g END,
                        CASE WHEN g % 2 = 0 THEN 'ERD' ELSE 'UML' END,
                        CAST(? AS jsonb),
                        1,
                        (g % 10 = 0),
                        CASE WHEN g % 5 = 0 THEN ?::uuid ELSE md5('exp1_owner_' || ((g % 100) + 1))::uuid END,
                        CASE WHEN g % 5 = 0 THEN ?::uuid ELSE md5('exp1_owner_' || ((g % 100) + 1))::uuid END,
                        TIMESTAMPTZ '2026-01-01 00:00:00+00' + ((g / 5) * INTERVAL '1 second'),
                        TIMESTAMPTZ '2026-01-01 00:00:00+00' + ((g / 5) * INTERVAL '1 second')
                    FROM generate_series(1, ?) g
                    """)) {
                ps.setString(1, largePayload);
                ps.setString(2, owner1.toString());
                ps.setString(3, owner1.toString());
                ps.setInt(4, rows);
                ps.executeUpdate();
            }

            // VACUUM ANALYZE để Visibility Map sạch -> cho phép Index-Only Scan thực thụ trên diagram_index
            st.execute("VACUUM ANALYZE " + schema + ".diagrams");
            st.execute("VACUUM ANALYZE " + schema + ".diagram_index");

            // Ghi nhận kích thước bảng + index + TOAST
            for (String tbl : List.of("diagrams", "diagram_index")) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT pg_relation_size('" + schema + "." + tbl + "'), "
                                + "pg_indexes_size('" + schema + "." + tbl + "'), "
                                + "pg_total_relation_size('" + schema + "." + tbl + "')")) {
                    rs.next();
                    long heapBytes = rs.getLong(1);
                    long indexBytes = rs.getLong(2);
                    long totalBytes = rs.getLong(3);
                    long toastBytes = Math.max(0L, totalBytes - heapBytes - indexBytes);
                    sizeCsvRows.add(String.format(Locale.ROOT, "%s,%d,%d,%d,%d,%d",
                            tbl, rows, heapBytes, toastBytes, indexBytes, totalBytes));
                }
            }

            int ownerCount = rows / 5;
            int publicCount = rows / 10;
            int ownerDeepOffset = Math.max(PAGE_SIZE, ownerCount / 2);
            int publicDeepOffset = Math.max(PAGE_SIZE, publicCount / 2);

            CursorAnchor ownerDeepAnchor = findAnchor(conn, "diagram_index", "owner_id = ?", List.of(owner1), ownerDeepOffset);
            CursorAnchor publicDeepAnchor = findAnchor(conn, "diagram_index", "is_public = true", List.of(), publicDeepOffset);

            // Các kịch bản so sánh trực tiếp diagrams (V6) vs diagram_index (V8)
            measureBothTables(conn, "owner_offset_first", "offset_with_count",
                    "owner_id = ?", List.of(owner1), 0, null, samples, results, explainLog);
            measureBothTables(conn, "owner_offset_deep", "offset_with_count",
                    "owner_id = ?", List.of(owner1), ownerDeepOffset, null, samples, results, explainLog);
            measureBothTables(conn, "owner_type_offset_first", "offset_with_count",
                    "owner_id = ? AND diagram_type = ?", List.of(owner1, "ERD"), 0, null, samples, results, explainLog);
            measureBothTables(conn, "public_offset_first", "offset_with_count",
                    "is_public = true", List.of(), 0, null, samples, results, explainLog);
            measureBothTables(conn, "owner_title_trgm", "offset_with_count",
                    "owner_id = ? AND upper(title) LIKE upper(?) ESCAPE '!'", List.of(owner1, "%Needle%"), 0, null,
                    samples, results, explainLog);
            measureBothTables(conn, "owner_cursor_first", "cursor_has_next",
                    "owner_id = ?", List.of(owner1), 0, null, samples, results, explainLog);
            measureBothTables(conn, "owner_cursor_deep", "cursor_has_next",
                    "owner_id = ?", List.of(owner1), 0, ownerDeepAnchor, samples, results, explainLog);
            measureBothTables(conn, "public_cursor_deep", "cursor_has_next",
                    "is_public = true", List.of(), 0, publicDeepAnchor, samples, results, explainLog);

            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private void measureBothTables(Connection conn,
                                   String scenario,
                                   String mode,
                                   String filter,
                                   List<Object> baseParams,
                                   int offset,
                                   CursorAnchor anchor,
                                   int samples,
                                   List<IndexBenchRow> results,
                                   StringBuilder explainLog) throws Exception {
        List<UUID> diagramsIds = null;
        List<UUID> indexIds = null;
        for (String table : List.of("diagrams", "diagram_index")) {
            String sql;
            List<Object> params = new ArrayList<>();
            if ("offset_with_count".equals(mode)) {
                sql = buildOffsetSql(table, filter);
                params.addAll(baseParams);
                params.add(PAGE_SIZE);
                params.add((long) offset);
            } else {
                sql = buildCursorSql(table, filter, anchor != null);
                params.addAll(baseParams);
                if (anchor != null) {
                    params.add(anchor.updatedAt());
                    params.add(anchor.id());
                }
                params.add(PAGE_SIZE + 1);
            }

            // Warmup & verify exact IDs
            int warmup = Math.min(8, Math.max(3, samples / 2));
            List<UUID> capturedIds = List.of();
            for (int i = 0; i < warmup; i++) {
                capturedIds = executeIdQuery(conn, sql, params);
            }
            if ("diagrams".equals(table)) {
                diagramsIds = capturedIds;
            } else {
                indexIds = capturedIds;
            }

            ExplainStats explain = runExplainAnalyze(conn, sql, params);
            explainLog.append("=== ").append(scenario).append(" | ").append(mode).append(" | ").append(table).append(" ===\n")
                    .append(explain.fullPlan()).append("\n\n");

            long[] nanos = new long[samples];
            int returned = capturedIds.size();
            for (int i = 0; i < samples; i++) {
                long start = System.nanoTime();
                returned = executeIdQuery(conn, sql, params).size();
                nanos[i] = System.nanoTime() - start;
            }
            Arrays.sort(nanos);
            double meanMs = Arrays.stream(nanos).average().orElseThrow() / 1_000_000.0;
            double medianMs = nanos[samples / 2] / 1_000_000.0;
            double p95Ms = nanos[(int) Math.ceil(samples * 0.95) - 1] / 1_000_000.0;
            double qps = meanMs > 0 ? 1000.0 / meanMs : 0.0;

            results.add(new IndexBenchRow(
                    scenario, mode, table, returned, meanMs, medianMs, p95Ms, qps,
                    explain.execTimeMs(), explain.sharedHits(), explain.sharedReads(),
                    explain.heapFetches(), explain.scanSummary()));
        }
        assertThat(indexIds)
                .as("Result IDs must match 100%% between diagram_index and diagrams for %s", scenario)
                .isEqualTo(diagramsIds);
    }

    private static String buildOffsetSql(String table, String filter) {
        return """
                WITH filtered AS NOT MATERIALIZED (
                    SELECT id, title, diagram_type, version, is_public, owner_id,
                           updated_by, created_at, updated_at
                    FROM %s WHERE %s
                )
                SELECT p.id, p.title, p.diagram_type, p.version, p.is_public, p.owner_id,
                       p.updated_by, p.created_at, p.updated_at, totals.total
                FROM (SELECT count(*) AS total FROM filtered) totals
                LEFT JOIN (
                    SELECT id, title, diagram_type, version, is_public, owner_id,
                           updated_by, created_at, updated_at
                    FROM filtered
                    ORDER BY updated_at DESC, id DESC
                    LIMIT ? OFFSET ?
                ) p ON true
                ORDER BY p.updated_at DESC, p.id DESC
                """.formatted(table, filter);
    }

    private static String buildCursorSql(String table, String filter, boolean hasAnchor) {
        String where = hasAnchor
                ? "(" + filter + ") AND (updated_at, id) < (CAST(? AS timestamptz), CAST(? AS uuid))"
                : "(" + filter + ")";
        return """
                SELECT id, title, diagram_type, version, is_public, owner_id,
                       updated_by, created_at, updated_at
                FROM %s
                WHERE %s
                ORDER BY updated_at DESC, id DESC
                LIMIT ?
                """.formatted(table, where);
    }

    private static CursorAnchor findAnchor(Connection conn, String table, String filter,
                                           List<Object> baseParams, int offset) throws Exception {
        String sql = "SELECT updated_at, id FROM " + table + " WHERE " + filter
                + " ORDER BY updated_at DESC, id DESC LIMIT 1 OFFSET ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = bindParams(ps, baseParams);
            ps.setInt(idx, Math.max(0, offset - 1));
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return new CursorAnchor(rs.getObject(1, OffsetDateTime.class), rs.getObject(2, UUID.class));
            }
        }
    }

    private static List<UUID> executeIdQuery(Connection conn, String sql, List<Object> params) throws Exception {
        List<UUID> ids = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindParams(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID id = rs.getObject(1, UUID.class);
                    if (id != null) {
                        ids.add(id);
                    }
                }
            }
        }
        return ids;
    }

    private static ExplainStats runExplainAnalyze(Connection conn, String sql, List<Object> params) throws Exception {
        StringBuilder plan = new StringBuilder();
        try (PreparedStatement ps = conn.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
            bindParams(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    plan.append(rs.getString(1)).append('\n');
                }
            }
        }
        String text = plan.toString();
        double execMs = extractDouble(text, "Execution Time:\\s+([0-9.]+)\\s+ms");
        long hits = extractFirstLong(text, "Buffers:[^\\n]*shared[^\\n]*hit=(\\d+)");
        long reads = extractFirstLong(text, "Buffers:[^\\n]*shared[^\\n]*read=(\\d+)");
        long heapFetches = sumMatches(text, "Heap Fetches:\\s+(\\d+)");
        String scanSummary = summarizeScans(text);
        return new ExplainStats(execMs, hits, reads, heapFetches, scanSummary, text.trim());
    }

    private static int bindParams(PreparedStatement ps, List<Object> params) throws Exception {
        int i = 1;
        for (Object p : params) {
            if (p instanceof OffsetDateTime odt) {
                ps.setObject(i++, odt);
            } else {
                ps.setObject(i++, p);
            }
        }
        return i;
    }

    // ------------------------------------------------------------------ Part B: CQRS Command/Query + Primary/Replica

    private void runPartBCqrsReplicaBenchmark(String replicaJdbcUrl,
                                              int readSamples,
                                              int concurrency,
                                              int loadDurationSec,
                                              List<ReplicaBenchRow> replicaRows,
                                              List<LoadLevelRow> loadLevelRows) throws Exception {
        // 1. Baseline: Single-Primary (replica disabled)
        try (SpringInstance single = startSpringInstance("all", false, "")) {
            String token = registerAndLogin(single, "exp1single");
            List<String> diagramIds = seedDiagramsViaApi(single, token, 12);
            waitForReplicaSync(replicaJdbcUrl, diagramIds.getLast());

            // Warmup
            for (int i = 0; i < 6; i++) {
                assertThat(sendGet(single, API + "/diagrams?pagination=cursor&size=10", token, null).statusCode())
                        .isEqualTo(200);
            }

            long primaryXactBefore = queryLong(postgresPrimary.getJdbcUrl(),
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");
            long replicaXactBefore = queryLong(replicaJdbcUrl,
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");

            MixedLoadResult singleResult = runMixedReadWriteLoad(single, single, token, diagramIds, readSamples, concurrency);

            long primaryXactAfter = queryLong(postgresPrimary.getJdbcUrl(),
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");
            long replicaXactAfter = queryLong(replicaJdbcUrl,
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");

            replicaRows.add(new ReplicaBenchRow(
                    "SINGLE_PRIMARY",
                    readSamples,
                    singleResult.writesCompleted(),
                    concurrency,
                    singleResult.readRps(),
                    singleResult.meanMs(),
                    singleResult.p50Ms(),
                    singleResult.p95Ms(),
                    readSamples,
                    0L,
                    0.0,
                    Math.max(0L, primaryXactAfter - primaryXactBefore),
                    Math.max(0L, replicaXactAfter - replicaXactBefore)));

            if (loadDurationSec > 0) {
                for (int users : List.of(10, 50, 100)) {
                    loadLevelRows.add(runClosedLoopLoadLevel(
                            "SINGLE_PRIMARY", single, single, token, diagramIds, users, loadDurationSec, false));
                }
            }
        }

        // 2. CQRS Split: Command instance (Primary only) + Query instance (Primary + Read Replica routing)
        try (SpringInstance commandNode = startSpringInstance("command", false, "");
             SpringInstance queryNode = startSpringInstance("query", true, replicaJdbcUrl)) {

            String token = registerAndLogin(commandNode, "exp1cqrs");
            List<String> diagramIds = seedDiagramsViaApi(commandNode, token, 12);
            waitForReplicaSync(replicaJdbcUrl, diagramIds.getLast());

            // Xác nhận Query node có DataSource routing + Primary/Replica pools riêng biệt
            assertThat(queryNode.context().containsBean("primaryDataSource")).isTrue();
            assertThat(queryNode.context().containsBean("replicaDataSource")).isTrue();
            DataSource primaryDs = queryNode.context().getBean("primaryDataSource", DataSource.class);
            DataSource replicaDs = queryNode.context().getBean("replicaDataSource", DataSource.class);
            try (Connection pc = primaryDs.getConnection(); Connection rc = replicaDs.getConnection()) {
                assertThat(queryBooleanOnConnection(pc, "SELECT pg_is_in_recovery()")).isFalse();
                assertThat(queryBooleanOnConnection(rc, "SELECT pg_is_in_recovery()")).isTrue();
            }

            // Kiểm chứng ReadConsistencyFilter: ghi trên Command node -> đọc ngay với X-Read-Preference: primary trên Query node
            String targetId = diagramIds.getFirst();
            JsonNode current = JSON.readTree(sendGet(commandNode, API + "/diagrams/" + targetId, token, null).body());
            String updatedTitle = "RYOW Verified " + UUID.randomUUID().toString().substring(0, 8);
            HttpResponse<String> putResp = sendPutDiagram(commandNode, token, targetId, updatedTitle,
                    current.path("diagramType").asText(), current.path("version").asInt(), true);
            assertThat(putResp.statusCode()).isEqualTo(200);
            HttpResponse<String> ryowResp = sendGet(queryNode, API + "/diagrams/" + targetId, token, "primary");
            assertThat(ryowResp.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(ryowResp.body()).path("title").asText()).isEqualTo(updatedTitle);

            // Warmup Query node
            for (int i = 0; i < 6; i++) {
                assertThat(sendGet(queryNode, API + "/diagrams?pagination=cursor&size=10", token, null).statusCode())
                        .isEqualTo(200);
            }

            long primaryConnBefore = queryHikariUsageCount(queryNode.context(), "HikariPool-Primary");
            long replicaConnBefore = queryHikariUsageCount(queryNode.context(), "HikariPool-Replica");
            long primaryXactBefore = queryLong(postgresPrimary.getJdbcUrl(),
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");
            long replicaXactBefore = queryLong(replicaJdbcUrl,
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");

            MixedLoadResult cqrsResult = runMixedReadWriteLoad(commandNode, queryNode, token, diagramIds, readSamples, concurrency);

            long primaryConnAfter = queryHikariUsageCount(queryNode.context(), "HikariPool-Primary");
            long replicaConnAfter = queryHikariUsageCount(queryNode.context(), "HikariPool-Replica");
            long primaryXactAfter = queryLong(postgresPrimary.getJdbcUrl(),
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");
            long replicaXactAfter = queryLong(replicaJdbcUrl,
                    "SELECT xact_commit FROM pg_stat_database WHERE datname = '" + DB_NAME + "'");

            long primaryReadConns = Math.max(0L, primaryConnAfter - primaryConnBefore);
            long replicaReadConns = Math.max(0L, replicaConnAfter - replicaConnBefore);
            long totalReadConns = primaryReadConns + replicaReadConns;
            double offloadPct = totalReadConns > 0 ? (replicaReadConns * 100.0) / totalReadConns : 0.0;

            replicaRows.add(new ReplicaBenchRow(
                    "CQRS_PRIMARY_REPLICA",
                    readSamples,
                    cqrsResult.writesCompleted(),
                    concurrency,
                    cqrsResult.readRps(),
                    cqrsResult.meanMs(),
                    cqrsResult.p50Ms(),
                    cqrsResult.p95Ms(),
                    primaryReadConns,
                    replicaReadConns,
                    offloadPct,
                    Math.max(0L, primaryXactAfter - primaryXactBefore),
                    Math.max(0L, replicaXactAfter - replicaXactBefore)));

            if (loadDurationSec > 0) {
                for (int users : List.of(10, 50, 100)) {
                    loadLevelRows.add(runClosedLoopLoadLevel(
                            "CQRS_PRIMARY_REPLICA", commandNode, queryNode, token, diagramIds, users, loadDurationSec, true));
                }
            }
        }
    }

    /**
     * Closed-loop load test ở các mức 10 / 50 / 100 virtual users (wait=0, tương đương Locust constant(0)):
     * 90% đọc (listing cursor trên diagram_index) + 10% ghi (PUT trên command node).
     */
    private LoadLevelRow runClosedLoopLoadLevel(String architecture,
                                                SpringInstance writeTarget,
                                                SpringInstance readTarget,
                                                String token,
                                                List<String> diagramIds,
                                                int users,
                                                int durationSec,
                                                boolean trackReplicaOffload) throws Exception {
        long warmEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < warmEnd) {
            sendGet(readTarget, API + "/diagrams?pagination=cursor&size=20", token, null);
        }

        long primaryConnBefore = trackReplicaOffload ? queryHikariUsageCount(readTarget.context(), "HikariPool-Primary") : 0L;
        long replicaConnBefore = trackReplicaOffload ? queryHikariUsageCount(readTarget.context(), "HikariPool-Replica") : 0L;

        int readerUsers = Math.max(1, users - Math.max(1, users / 10));
        int writerUsers = Math.max(1, users - readerUsers);
        String writeDiagramId = diagramIds.getLast();
        JsonNode initialCur = JSON.readTree(sendGet(writeTarget, API + "/diagrams/" + writeDiagramId, token, null).body());
        AtomicInteger sharedVersion = new AtomicInteger(initialCur.path("version").asInt());
        Object writeLock = new Object();

        List<Long> readLatencies = java.util.Collections.synchronizedList(new ArrayList<>(4096));
        List<Long> writeLatencies = java.util.Collections.synchronizedList(new ArrayList<>(512));
        AtomicInteger errors = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(users);
        long measureStart = System.nanoTime();
        long measureEnd = measureStart + TimeUnit.SECONDS.toNanos(durationSec);
        List<Future<?>> futures = new ArrayList<>(users);

        for (int u = 0; u < readerUsers; u++) {
            final int userIdx = u;
            futures.add(pool.submit(() -> {
                int iter = 0;
                while (System.nanoTime() < measureEnd) {
                    String path = ((userIdx + iter++) % 2 == 0)
                            ? API + "/diagrams?pagination=cursor&size=20"
                            : API + "/diagrams/public?pagination=cursor&size=20";
                    long s = System.nanoTime();
                    try {
                        HttpResponse<String> resp = sendGet(readTarget, path, token, null);
                        long elapsed = System.nanoTime() - s;
                        if (resp.statusCode() == 200) {
                            readLatencies.add(elapsed);
                        } else {
                            errors.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        errors.incrementAndGet();
                    }
                }
            }));
        }

        for (int w = 0; w < writerUsers; w++) {
            futures.add(pool.submit(() -> {
                while (System.nanoTime() < measureEnd) {
                    long s = System.nanoTime();
                    try {
                        HttpResponse<String> resp;
                        synchronized (writeLock) {
                            int v = sharedVersion.get();
                            resp = sendPutDiagram(writeTarget, token, writeDiagramId,
                                    "Load " + users + "u v" + (v + 1), "UML", v, true);
                            if (resp.statusCode() == 200) {
                                sharedVersion.set(JSON.readTree(resp.body()).path("version").asInt());
                            }
                        }
                        long elapsed = System.nanoTime() - s;
                        if (resp.statusCode() == 200) {
                            writeLatencies.add(elapsed);
                        } else {
                            errors.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        errors.incrementAndGet();
                    }
                }
            }));
        }

        for (Future<?> f : futures) {
            f.get(durationSec + 30L, TimeUnit.SECONDS);
        }
        pool.shutdown();
        pool.awaitTermination(15, TimeUnit.SECONDS);

        double actualSec = (System.nanoTime() - measureStart) / 1_000_000_000.0;
        long primaryConnAfter = trackReplicaOffload ? queryHikariUsageCount(readTarget.context(), "HikariPool-Primary") : 0L;
        long replicaConnAfter = trackReplicaOffload ? queryHikariUsageCount(readTarget.context(), "HikariPool-Replica") : 0L;
        long pDelta = Math.max(0L, primaryConnAfter - primaryConnBefore);
        long rDelta = Math.max(0L, replicaConnAfter - replicaConnBefore);
        double offloadPct = trackReplicaOffload && (pDelta + rDelta) > 0
                ? (rDelta * 100.0) / (pDelta + rDelta) : 0.0;

        long[] rArr = readLatencies.stream().mapToLong(Long::longValue).sorted().toArray();
        long[] wArr = writeLatencies.stream().mapToLong(Long::longValue).sorted().toArray();
        long rCount = rArr.length;
        long wCount = wArr.length;
        long total = rCount + wCount + errors.get();

        return new LoadLevelRow(
                architecture,
                users,
                durationSec,
                total,
                rCount,
                wCount,
                errors.get(),
                actualSec > 0 ? (rCount + wCount) / actualSec : 0.0,
                actualSec > 0 ? rCount / actualSec : 0.0,
                actualSec > 0 ? wCount / actualSec : 0.0,
                percentileMs(rArr, 0.50),
                percentileMs(rArr, 0.95),
                percentileMs(rArr, 0.99),
                percentileMs(wArr, 0.50),
                percentileMs(wArr, 0.95),
                offloadPct);
    }

    private static double percentileMs(long[] sortedNanos, double p) {
        if (sortedNanos.length == 0) {
            return 0.0;
        }
        int idx = Math.min(sortedNanos.length - 1, Math.max(0, (int) Math.ceil(sortedNanos.length * p) - 1));
        return sortedNanos[idx] / 1_000_000.0;
    }

    private record MixedLoadResult(double readRps, double meanMs, double p50Ms, double p95Ms, int writesCompleted) {}

    private MixedLoadResult runMixedReadWriteLoad(SpringInstance writeTarget,
                                                  SpringInstance readTarget,
                                                  String token,
                                                  List<String> diagramIds,
                                                  int readSamples,
                                                  int concurrency) throws Exception {
        AtomicBoolean stopWrites = new AtomicBoolean(false);
        AtomicInteger writesDone = new AtomicInteger(0);
        String writeDiagramId = diagramIds.getLast();

        ExecutorService writerPool = Executors.newSingleThreadExecutor();
        Future<?> writerFuture = writerPool.submit(() -> {
            try {
                JsonNode cur = JSON.readTree(sendGet(writeTarget, API + "/diagrams/" + writeDiagramId, token, null).body());
                int version = cur.path("version").asInt();
                while (!stopWrites.get()) {
                    HttpResponse<String> r = sendPutDiagram(writeTarget, token, writeDiagramId,
                            "Write Load v" + (version + 1), "UML", version, true);
                    if (r.statusCode() == 200) {
                        version = JSON.readTree(r.body()).path("version").asInt();
                        writesDone.incrementAndGet();
                    }
                    Thread.sleep(15);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        ExecutorService readerPool = Executors.newFixedThreadPool(concurrency);
        long[] latencies = new long[readSamples];
        long wallStart = System.nanoTime();
        try {
            List<Callable<Long>> tasks = new ArrayList<>(readSamples);
            for (int i = 0; i < readSamples; i++) {
                final int idx = i;
                tasks.add(() -> {
                    String path = switch (idx % 3) {
                        case 0 -> API + "/diagrams?pagination=cursor&size=10";
                        case 1 -> API + "/diagrams/public?pagination=cursor&size=10";
                        default -> API + "/diagrams/" + diagramIds.get(idx % (diagramIds.size() - 1));
                    };
                    long s = System.nanoTime();
                    HttpResponse<String> resp = sendGet(readTarget, path, token, null);
                    long elapsed = System.nanoTime() - s;
                    assertThat(resp.statusCode()).as("GET %s body=%s", path, resp.body()).isEqualTo(200);
                    return elapsed;
                });
            }
            List<Future<Long>> futures = readerPool.invokeAll(tasks);
            for (int i = 0; i < readSamples; i++) {
                latencies[i] = futures.get(i).get();
            }
        } finally {
            stopWrites.set(true);
            writerPool.shutdown();
            readerPool.shutdown();
            writerFuture.get(15, TimeUnit.SECONDS);
            readerPool.awaitTermination(15, TimeUnit.SECONDS);
        }
        double wallSeconds = (System.nanoTime() - wallStart) / 1_000_000_000.0;
        Arrays.sort(latencies);
        double meanMs = Arrays.stream(latencies).average().orElseThrow() / 1_000_000.0;
        double p50Ms = latencies[readSamples / 2] / 1_000_000.0;
        double p95Ms = latencies[(int) Math.ceil(readSamples * 0.95) - 1] / 1_000_000.0;
        double rps = wallSeconds > 0 ? readSamples / wallSeconds : 0.0;
        return new MixedLoadResult(rps, meanMs, p50Ms, p95Ms, writesDone.get());
    }

    private long queryHikariUsageCount(ConfigurableApplicationContext ctx, String poolName) {
        var registry = ctx.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        var timer = registry.find("hikaricp.connections.usage").tag("pool", poolName).timer();
        return timer == null ? 0L : timer.count();
    }

    // ------------------------------------------------------------------ Spring Boot & HTTP Helpers

    private record SpringInstance(ConfigurableApplicationContext context, int port) implements AutoCloseable {
        @Override
        public void close() {
            context.close();
        }
    }

    private SpringInstance startSpringInstance(String cqrsRole, boolean replicaEnabled, String replicaJdbcUrl) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.port", "0");
        props.put("spring.datasource.url", postgresPrimary.getJdbcUrl());
        props.put("spring.datasource.username", DB_USER);
        props.put("spring.datasource.password", DB_PASS);
        props.put("spring.datasource.hikari.maximum-pool-size", "10");
        props.put("spring.datasource.hikari.minimum-idle", "2");
        props.put("app.cqrs.role", cqrsRole);
        props.put("app.datasource.replica.enabled", String.valueOf(replicaEnabled));
        if (replicaEnabled) {
            props.put("app.datasource.replica.url", replicaJdbcUrl);
            props.put("app.datasource.replica.username", DB_USER);
            props.put("app.datasource.replica.password", DB_PASS);
            props.put("app.datasource.replica.maximum-pool-size", "10");
            props.put("app.datasource.replica.minimum-idle", "2");
        }
        props.put("cache.mode", "disabled");
        props.put("export.async.enabled", "false");
        props.put("storage.minio.enabled", "false");
        props.put("rate-limit.auth.max-requests", "1000000");
        props.put("rate-limit.throttling.anonymous-max-requests", "1000000");
        props.put("rate-limit.throttling.authenticated-max-requests", "1000000");
        props.put("rate-limit.throttling.heavy-max-requests", "1000000");
        props.put("spring.flyway.enabled", String.valueOf(!replicaEnabled));
        props.put("jwt.secret", "exp1-cqrs-replica-benchmark-secret-32chars!!");

        String[] args = props.entrySet().stream()
                .map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);

        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(DiagramioApplication.class)
                .web(WebApplicationType.SERVLET)
                .run(args);
        int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
        return new SpringInstance(ctx, port);
    }

    private String registerAndLogin(SpringInstance instance, String prefix) throws Exception {
        String u = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String email = u + "@exp1.test";
        ObjectNode reg = JSON.createObjectNode();
        reg.put("username", u);
        reg.put("email", email);
        reg.put("password", PASSWORD);
        HttpResponse<String> r = sendJson("POST", instance, API + "/auth/register", null, reg.toString());
        assertThat(r.statusCode()).as("register: %s", r.body()).isEqualTo(201);

        ObjectNode login = JSON.createObjectNode();
        login.put("email", email);
        login.put("password", PASSWORD);
        HttpResponse<String> l = sendJson("POST", instance, API + "/auth/login", null, login.toString());
        assertThat(l.statusCode()).as("login: %s", l.body()).isEqualTo(200);
        return JSON.readTree(l.body()).path("accessToken").asText();
    }

    private List<String> seedDiagramsViaApi(SpringInstance instance, String token, int count) throws Exception {
        List<String> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ObjectNode body = JSON.createObjectNode();
            body.put("title", "CQRS Bench Diagram " + i);
            body.put("diagramType", i % 2 == 0 ? "ERD" : "UML");
            HttpResponse<String> r = sendJson("POST", instance, API + "/diagrams", token, body.toString());
            assertThat(r.statusCode()).isEqualTo(201);
            String id = JSON.readTree(r.body()).path("id").asText();
            HttpResponse<String> pub = sendPutDiagram(instance, token, id, "CQRS Bench Diagram " + i,
                    i % 2 == 0 ? "ERD" : "UML", 1, true);
            assertThat(pub.statusCode()).isEqualTo(200);
            ids.add(id);
        }
        return ids;
    }

    private HttpResponse<String> sendPutDiagram(SpringInstance instance, String token, String id,
                                                String title, String type, int version, boolean isPublic) throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("title", title);
        body.put("diagramType", type);
        body.put("version", version);
        body.put("isPublic", isPublic);
        body.set("data", JSON.readTree("{\"nodes\":[{\"id\":\"n1\",\"label\":\"payload-" + version + "\"}],\"edges\":[]}"));
        return sendJson("PUT", instance, API + "/diagrams/" + id, token, body.toString());
    }

    private HttpResponse<String> sendGet(SpringInstance instance, String path, String token, String readPref) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + instance.port() + path))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (readPref != null) {
            b.header("X-Read-Preference", readPref);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendJson(String method, SpringInstance instance, String path,
                                          String token, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + instance.port() + path))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------ PostgreSQL & Output Helpers

    private static void waitUntilReplicaInRecovery() {
        String replicaUrl = "jdbc:postgresql://" + postgresReplica.getHost() + ":"
                + postgresReplica.getMappedPort(5432) + "/" + DB_NAME;
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (queryBoolean(replicaUrl, "SELECT pg_is_in_recovery()")) {
                    return;
                }
            } catch (Exception ignored) {
                // Replica đang khởi động sau pg_basebackup
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for PostgreSQL replica", ex);
            }
        }
        throw new IllegalStateException("PostgreSQL replica did not enter recovery mode in time");
    }

    private static void waitForReplicaSync(String replicaJdbcUrl, String diagramId) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            try (Connection c = DriverManager.getConnection(replicaJdbcUrl, DB_USER, DB_PASS);
                 PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM diagram_index WHERE id = ?::uuid")) {
                ps.setString(1, diagramId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        return;
                    }
                }
            } catch (Exception ignored) {
                // Chờ WAL streaming replicate sang replica
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Replica did not catch up diagram " + diagramId + " in time");
    }

    private static boolean queryBoolean(String jdbcUrl, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, DB_USER, DB_PASS)) {
            return queryBooleanOnConnection(c, sql);
        }
    }

    private static boolean queryBooleanOnConnection(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    private static long queryLong(String jdbcUrl, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, DB_USER, DB_PASS);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String queryString(String jdbcUrl, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, DB_USER, DB_PASS);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static double extractDouble(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? Double.parseDouble(m.group(1)) : 0.0;
    }

    private static long extractFirstLong(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? Long.parseLong(m.group(1)) : 0L;
    }

    private static long sumMatches(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        long total = 0L;
        while (m.find()) {
            total += Long.parseLong(m.group(1));
        }
        return total;
    }

    private static String summarizeScans(String plan) {
        List<String> found = new ArrayList<>();
        for (String node : List.of("Index Only Scan", "Index Scan", "Bitmap Heap Scan", "Bitmap Index Scan", "Seq Scan")) {
            if (plan.contains(node)) {
                found.add(node);
            }
        }
        return String.join(" + ", found);
    }

    private static void writeIndexTableCsv(Path file, List<IndexBenchRow> rows) throws IOException {
        StringBuilder sb = new StringBuilder(
                "scenario,mode,table,returned_rows,mean_ms,median_ms,p95_ms,qps,pg_exec_ms,shared_hit_blocks,shared_read_blocks,heap_fetches,scan_summary\n");
        for (IndexBenchRow r : rows) {
            sb.append(String.format(Locale.ROOT,
                    "%s,%s,%s,%d,%.3f,%.3f,%.3f,%.2f,%.3f,%d,%d,%d,\"%s\"%n",
                    r.scenario(), r.mode(), r.table(), r.rowsReturned(),
                    r.meanMs(), r.medianMs(), r.p95Ms(), r.qps(),
                    r.pgExecMs(), r.sharedHits(), r.sharedReads(), r.heapFetches(), r.scanSummary()));
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void writeTableSizesCsv(Path file, List<String> rows) throws IOException {
        StringBuilder sb = new StringBuilder("table,rows,heap_bytes,toast_bytes,index_bytes,total_bytes\n");
        for (String r : rows) {
            sb.append(r).append('\n');
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void writeReplicaRoutingCsv(Path file, List<ReplicaBenchRow> rows) throws IOException {
        StringBuilder sb = new StringBuilder(
                "architecture,read_samples,writes_completed,concurrency,read_rps,read_mean_ms,read_p50_ms,read_p95_ms,"
                        + "primary_read_conns,replica_read_conns,replica_offload_pct,primary_xact_delta,replica_xact_delta\n");
        for (ReplicaBenchRow r : rows) {
            sb.append(String.format(Locale.ROOT,
                    "%s,%d,%d,%d,%.2f,%.3f,%.3f,%.3f,%d,%d,%.2f,%d,%d%n",
                    r.architecture(), r.readSamples(), r.writeCount(), r.concurrency(),
                    r.rps(), r.meanMs(), r.p50Ms(), r.p95Ms(),
                    r.primaryReadConnections(), r.replicaReadConnections(), r.replicaOffloadPct(),
                    r.primaryXactDelta(), r.replicaXactDelta()));
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void writeLoadLevelsCsv(Path file, List<LoadLevelRow> rows) throws IOException {
        StringBuilder sb = new StringBuilder(
                "architecture,users,duration_sec,total_requests,read_requests,write_requests,errors,"
                        + "total_rps,read_rps,write_rps,read_p50_ms,read_p95_ms,read_p99_ms,"
                        + "write_p50_ms,write_p95_ms,replica_offload_pct\n");
        for (LoadLevelRow r : rows) {
            sb.append(String.format(Locale.ROOT,
                    "%s,%d,%d,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.3f,%.3f,%.3f,%.3f,%.3f,%.2f%n",
                    r.architecture(), r.users(), r.durationSec(),
                    r.totalRequests(), r.readRequests(), r.writeRequests(), r.errors(),
                    r.totalRps(), r.readRps(), r.writeRps(),
                    r.readP50Ms(), r.readP95Ms(), r.readP99Ms(),
                    r.writeP50Ms(), r.writeP95Ms(), r.replicaOffloadPct()));
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void writeEnvironment(Path file, int rows, int samples, int readSamples,
                                         int concurrency, String replicaJdbcUrl) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("Measured at UTC: ").append(Instant.now()).append('\n');
        sb.append("OS: ").append(System.getProperty("os.name")).append(' ')
                .append(System.getProperty("os.version")).append(' ')
                .append(System.getProperty("os.arch")).append('\n');
        sb.append("Java: ").append(System.getProperty("java.version"))
                .append("; JVM visible processors: ").append(Runtime.getRuntime().availableProcessors()).append('\n');
        sb.append("PostgreSQL Primary: ").append(queryString(postgresPrimary.getJdbcUrl(), "SELECT version()")).append('\n');
        sb.append("PostgreSQL Replica: ").append(queryString(replicaJdbcUrl, "SELECT version()")).append('\n');
        sb.append("Part A config: rows=").append(rows)
                .append(", payload=8192 bytes/node, samples=").append(samples).append(", page_size=").append(PAGE_SIZE).append('\n');
        sb.append("Part B config: readSamples=").append(readSamples)
                .append(", concurrency=").append(concurrency)
                .append(", cache.mode=disabled, export.async.enabled=false\n");
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }
}
