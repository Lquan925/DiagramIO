import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Benchmark đo chi phí đếm tổng count(*), OFFSET và Keyset Cursor với hasNext trên PostgreSQL
 * cho 4 nhóm kịch bản: trang đầu, trang sâu, lọc theo diagramType và tìm kiếm tên qua pg_trgm.
 */
public class CursorPaginationBenchmark {

    private static final int PAGE_SIZE = 20;
    private static volatile long consumed;

    record Scenario(String name, String predicate, int depthOffset) {}
    record CursorAnchor(OffsetDateTime updatedAt, UUID id) {}
    record Sample(double meanMs, double medianMs, double p95Ms, int rowsReturned, long sharedHits, long sharedReads) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException(
                    "Usage: java -cp <postgresql.jar> scripts/performance/CursorPaginationBenchmark.java "
                            + "<jdbcUrl> <outputDirectory> [rows=100000] [repeats=30]");
        }
        String url = args[0];
        Path output = Path.of(args[1]);
        int rows = args.length > 2 ? Integer.parseInt(args[2]) : 100000;
        int repeats = args.length > 3 ? Integer.parseInt(args[3]) : 30;
        if (rows < 1000 || repeats < 5) {
            throw new IllegalArgumentException("rows >= 1000 and repeats >= 5 are required");
        }

        String offsetCteSql = extractSql(
                "String sql = \"\"\"(.*?)\"\"\"\\.formatted\\(filter\\);",
                "offset CTE");
        String cursorBaseSql = extractSql(
                "String cursorSql = \"\"\"(.*?)\"\"\"\\.formatted\\(where\\);",
                "cursor keyset");

        Files.createDirectories(output);
        String database = "cursor_bench_" + UUID.randomUUID().toString().replace("-", "");
        String user = System.getenv().getOrDefault("BENCHMARK_DB_USER", "benchmark");
        String password = System.getenv().getOrDefault("BENCHMARK_DB_PASSWORD", "");

        StringBuilder report = new StringBuilder();
        StringBuilder plans = new StringBuilder();
        StringBuilder csv = new StringBuilder(
                "phase,scenario,mean_ms,median_ms,p95_ms,jdbc_queries_per_second,returned_rows,shared_hit_blocks,shared_read_blocks\n");
        StringBuilder raw = new StringBuilder("phase,scenario,sample,elapsed_ms,returned_rows\n");

        report.append("Measured at UTC: ").append(Instant.now()).append('\n');
        report.append("OS: ").append(System.getProperty("os.name")).append(' ')
                .append(System.getProperty("os.version")).append(' ')
                .append(System.getProperty("os.arch")).append('\n');
        report.append("Java: ").append(System.getProperty("java.version"))
                .append("; JVM visible processors: ").append(Runtime.getRuntime().availableProcessors()).append('\n');
        report.append("Rows: ").append(rows)
                .append("; heavy owner owner1: 20%; public: 10%; payload: 8192 ASCII chars/node; ")
                .append("5-row timestamp ties; page size: ").append(PAGE_SIZE).append('\n');
        report.append("Warmup: 10 runs per phase and scenario; samples: ").append(repeats)
                .append("; single sequential JDBC connection; warm buffer cache; PreparedStatement execution.\n");
        report.append("Phases:\n");
        report.append("  offset_with_count = production CTE - WITH filtered ... SELECT count(*) ... LIMIT 20 OFFSET :offset\n");
        report.append("  offset_no_count   = metadata SELECT ... ORDER BY updated_at DESC, id DESC LIMIT 21 OFFSET :offset - without count\n");
        report.append("  cursor_has_next   = production keyset (updated_at, id) < (:u, :id) LIMIT 21 - without count and OFFSET\n");
        report.append("  count_only        = standalone SELECT count(*) FROM diagrams WHERE <predicate>\n");
        for (String source : List.of(
                "scripts/performance/CursorPaginationBenchmark.java",
                "src/main/java/com/diagramio/infrastructure/diagram/DiagramRepositoryAdapter.java",
                "src/main/resources/db/migration/V6__optimize_diagram_listing.sql")) {
            report.append("SHA-256 ").append(source).append(": ").append(sha256(Path.of(source))).append('\n');
        }

        try (Connection admin = DriverManager.getConnection(url, user, password)) {
            try (Statement create = admin.createStatement()) {
                create.execute("create database " + database);
            }
            try (Connection connection = DriverManager.getConnection(databaseUrl(url, database), user, password);
                 Statement statement = connection.createStatement()) {

                statement.execute("create schema " + database);
                statement.execute("set search_path to " + database + ",public");
                report.append("PostgreSQL: ").append(scalar(statement, "select version()")).append('\n');
                for (String setting : List.of(
                        "shared_buffers", "work_mem", "effective_cache_size",
                        "max_parallel_workers_per_gather", "jit")) {
                    report.append(setting).append(": ").append(scalar(statement, "show " + setting)).append('\n');
                }

                for (String migration : List.of(
                        "V1__create_tables.sql",
                        "V2__seed_sample_user.sql",
                        "V3__create_refresh_tokens.sql",
                        "V4__add_share_expiry.sql",
                        "V5__add_token_family_and_revocation_to_refresh_tokens.sql",
                        "V6__optimize_diagram_listing.sql")) {
                    statement.execute(Files.readString(
                            Path.of("src/main/resources/db/migration", migration), StandardCharsets.UTF_8));
                }

                statement.execute(
                        "insert into users(id,username,email,password_hash) "
                                + "select md5('owner'||g)::uuid,'bench'||g,'bench'||g||'@invalid','unused' "
                                + "from generate_series(1,100) g");

                String seedSql = "with payload as (select string_agg(md5(k::text),'') txt from generate_series(1,256) k) "
                        + "insert into diagrams(id,title,diagram_type,data,version,is_public,owner_id,updated_by,created_at,updated_at) "
                        + "select md5(g::text)::uuid,"
                        + "case when g%101=0 then 'Needle Invoice '||g else 'Model '||g end,"
                        + "case when g%2=0 then 'UML' else 'ERD' end,"
                        + "jsonb_build_object('nodes',jsonb_build_array(jsonb_build_object('id',g,'payload',payload.txt)),'edges','[]'::jsonb),"
                        + "1,g%10=0,md5('owner'||case when g<=" + (rows / 5) + " then 1 else 2+g%99 end)::uuid,null,"
                        + "timestamptz '2026-11-24 00:00:00+00'+(g/5)*interval '1 second',"
                        + "timestamptz '2026-11-24 00:00:00+00'+(g/5)*interval '1 second' "
                        + "from generate_series(1," + rows + ") g cross join payload";

                long seedStart = System.nanoTime();
                statement.execute(seedSql);
                statement.execute("vacuum (analyze) diagrams");
                report.append("Seed seconds: ").append((System.nanoTime() - seedStart) / 1_000_000_000d).append('\n');
                report.append("Diagrams relation bytes (with V6 indexes): ")
                        .append(scalar(statement, "select pg_total_relation_size('diagrams')")).append('\n');

                int heavyOwnerRows = rows / 5;
                int deep10k = Math.max(20, heavyOwnerRows / 2);
                int deep19k = Math.max(20, heavyOwnerRows - 1000);
                int publicDeep5k = Math.max(20, (rows / 10) / 2);
                int typeDeep5k = Math.max(20, (heavyOwnerRows / 2) / 2);
                int titleDeep150 = Math.min(150, Math.max(20, (heavyOwnerRows / 101) - 25));

                List<Scenario> scenarios = List.of(
                        new Scenario("owner_first_page", "owner_id=md5('owner1')::uuid", 0),
                        new Scenario("owner_deep_page_10k", "owner_id=md5('owner1')::uuid", deep10k),
                        new Scenario("owner_deep_page_19k", "owner_id=md5('owner1')::uuid", deep19k),
                        new Scenario("owner_empty_page", "owner_id=md5('owner1')::uuid", heavyOwnerRows),
                        new Scenario("public_first_page", "is_public=true", 0),
                        new Scenario("public_deep_page_5k", "is_public=true", publicDeep5k),
                        new Scenario("owner_type_first_page", "owner_id=md5('owner1')::uuid and diagram_type='UML'", 0),
                        new Scenario("owner_type_deep_page_5k", "owner_id=md5('owner1')::uuid and diagram_type='UML'", typeDeep5k),
                        new Scenario("owner_title_first_page", "owner_id=md5('owner1')::uuid and upper(title) like upper('%Needle%') escape '!'", 0),
                        new Scenario("owner_title_deep_page_150", "owner_id=md5('owner1')::uuid and upper(title) like upper('%Needle%') escape '!'", titleDeep150),
                        new Scenario("owner_type_title_first", "owner_id=md5('owner1')::uuid and diagram_type='UML' and upper(title) like upper('%Needle%') escape '!'", 0),
                        new Scenario("owner_no_match", "owner_id=md5('owner1')::uuid and upper(title) like upper('%AbsentTitle%') escape '!'", 0)
                );

                for (Scenario scenario : scenarios) {
                    CursorAnchor anchor = resolveAnchor(connection, scenario);
                    List<String> expectedIds = expectedIds(connection, scenario);
                    boolean expectedHasNext = expectedHasNext(connection, scenario);

                    for (String phase : List.of("offset_with_count", "offset_no_count", "cursor_has_next", "count_only")) {
                        String sql = buildQuerySql(phase, scenario, anchor, offsetCteSql, cursorBaseSql);
                        validatePhase(connection, phase, sql, scenario, anchor, expectedIds, expectedHasNext);

                        for (int i = 0; i < 10; i++) {
                            executePrepared(connection, phase, sql, scenario, anchor);
                        }
                        Sample sample = measure(connection, phase, sql, scenario, anchor, repeats, raw);

                        String explainSql = buildExplainSql(phase, scenario, anchor, offsetCteSql, cursorBaseSql);
                        StringBuilder planText = new StringBuilder();
                        long hitBlocks = 0;
                        long readBlocks = 0;
                        boolean inPlanning = false;
                        try (ResultSet rs = statement.executeQuery("explain (analyze,buffers,settings,format text) " + explainSql)) {
                            while (rs.next()) {
                                String line = rs.getString(1);
                                planText.append(line).append('\n');
                                String trimmed = line.trim();
                                if ("Planning:".equals(trimmed)) {
                                    inPlanning = true;
                                } else if (!inPlanning && (trimmed.startsWith("Buffers:") || line.contains("Buffers: shared"))) {
                                    // Lấy dòng Buffers tổng hợp của root execution node, bỏ qua phần Planning:
                                    if (hitBlocks == 0 && readBlocks == 0) {
                                        hitBlocks = parseBufferCount(line, "hit=");
                                        readBlocks = parseBufferCount(line, "read=");
                                    }
                                }
                            }
                        }

                        csv.append(String.format(
                                Locale.ROOT,
                                "%s,%s,%.3f,%.3f,%.3f,%.3f,%d,%d,%d%n",
                                phase,
                                scenario.name(),
                                sample.meanMs(),
                                sample.medianMs(),
                                sample.p95Ms(),
                                1000.0 / sample.meanMs(),
                                sample.rowsReturned(),
                                hitBlocks,
                                readBlocks));

                        plans.append("\n=== ").append(phase).append(" / ").append(scenario.name()).append(" ===\n")
                                .append(explainSql).append(";\n")
                                .append(planText);

                        System.out.printf(
                                Locale.ROOT,
                                "%-18s %-26s median=%.3f ms  p95=%.3f ms  hits=%d  reads=%d%n",
                                phase, scenario.name(), sample.medianMs(), sample.p95Ms(), hitBlocks, readBlocks);
                    }
                }
            } finally {
                try (Statement drop = admin.createStatement()) {
                    drop.execute("drop database " + database + " with (force)");
                }
            }
        } finally {
            Files.writeString(output.resolve("environment.txt"), report, StandardCharsets.UTF_8);
            Files.writeString(output.resolve("results.csv"), csv, StandardCharsets.UTF_8);
            Files.writeString(output.resolve("raw_samples.csv"), raw, StandardCharsets.UTF_8);
            Files.writeString(output.resolve("explain-plans.txt"), plans, StandardCharsets.UTF_8);
        }
    }

    private static String extractSql(String regex, String label) throws Exception {
        String source = Files.readString(
                Path.of("src/main/java/com/diagramio/infrastructure/diagram/DiagramRepositoryAdapter.java"));
        Matcher matcher = Pattern.compile(regex, Pattern.DOTALL).matcher(source);
        if (!matcher.find()) {
            throw new IllegalStateException("Cannot locate " + label + " SQL in DiagramRepositoryAdapter.java");
        }
        return matcher.group(1).replace("{h-schema}", "").stripIndent().trim();
    }

    private static CursorAnchor resolveAnchor(Connection connection, Scenario scenario) throws Exception {
        if (scenario.depthOffset() == 0) {
            return null;
        }
        // Lấy phần tử ngay trước trang sâu ở vị trí depthOffset - 1 làm mốc cursor.
        // Nếu depthOffset >= tổng dòng ở trang rỗng, lấy phần tử cuối cùng của tập dữ liệu.
        String sql = "select updated_at, id from diagrams where " + scenario.predicate()
                + " order by updated_at desc, id desc offset ? rows fetch first 1 row only";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, scenario.depthOffset() - 1);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new CursorAnchor(rs.getObject(1, OffsetDateTime.class), (UUID) rs.getObject(2));
                }
            }
        }
        String lastSql = "select updated_at, id from diagrams where " + scenario.predicate()
                + " order by updated_at asc, id asc fetch first 1 row only";
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(lastSql)) {
            if (rs.next()) {
                return new CursorAnchor(rs.getObject(1, OffsetDateTime.class), (UUID) rs.getObject(2));
            }
        }
        return null;
    }

    private static List<String> expectedIds(Connection connection, Scenario scenario) throws Exception {
        List<String> ids = new ArrayList<>();
        String sql = "select id from diagrams where " + scenario.predicate()
                + " order by updated_at desc, id desc offset ? rows fetch first ? rows only";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, scenario.depthOffset());
            ps.setInt(2, PAGE_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
        }
        return ids;
    }

    private static boolean expectedHasNext(Connection connection, Scenario scenario) throws Exception {
        String sql = "select 1 from diagrams where " + scenario.predicate()
                + " order by updated_at desc, id desc offset ? rows fetch first 1 row only";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, scenario.depthOffset() + PAGE_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String buildQuerySql(String phase, Scenario scenario, CursorAnchor anchor,
                                        String offsetCteSql, String cursorBaseSql) {
        return switch (phase) {
            case "offset_with_count" -> offsetCteSql.formatted(scenario.predicate())
                    .replace(":size", "?")
                    .replace(":offset", "?");
            case "offset_no_count" -> "SELECT id, title, diagram_type, version, is_public, owner_id, "
                    + "updated_by, created_at, updated_at FROM diagrams WHERE " + scenario.predicate()
                    + " ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?";
            case "cursor_has_next" -> {
                StringBuilder where = new StringBuilder("(").append(scenario.predicate()).append(")");
                if (anchor != null) {
                    where.append(" AND (updated_at, id) < (CAST(? AS timestamptz), CAST(? AS uuid))");
                }
                yield cursorBaseSql.formatted(where).replace(":limitPlusOne", "?");
            }
            case "count_only" -> "SELECT count(*) FROM diagrams WHERE " + scenario.predicate();
            default -> throw new IllegalArgumentException("Unknown phase: " + phase);
        };
    }

    private static String buildExplainSql(String phase, Scenario scenario, CursorAnchor anchor,
                                          String offsetCteSql, String cursorBaseSql) {
        return switch (phase) {
            case "offset_with_count" -> offsetCteSql.formatted(scenario.predicate())
                    .replace(":size", Integer.toString(PAGE_SIZE))
                    .replace(":offset", Integer.toString(scenario.depthOffset()));
            case "offset_no_count" -> "SELECT id, title, diagram_type, version, is_public, owner_id, "
                    + "updated_by, created_at, updated_at FROM diagrams WHERE " + scenario.predicate()
                    + " ORDER BY updated_at DESC, id DESC LIMIT " + (PAGE_SIZE + 1) + " OFFSET " + scenario.depthOffset();
            case "cursor_has_next" -> {
                StringBuilder where = new StringBuilder("(").append(scenario.predicate()).append(")");
                if (anchor != null) {
                    where.append(" AND (updated_at, id) < (timestamptz '")
                            .append(anchor.updatedAt().withOffsetSameInstant(ZoneOffset.UTC))
                            .append("', '").append(anchor.id()).append("'::uuid)");
                }
                yield cursorBaseSql.formatted(where).replace(":limitPlusOne", Integer.toString(PAGE_SIZE + 1));
            }
            case "count_only" -> "SELECT count(*) FROM diagrams WHERE " + scenario.predicate();
            default -> throw new IllegalArgumentException("Unknown phase: " + phase);
        };
    }

    private static List<String> executePrepared(Connection connection, String phase, String sql,
                                                Scenario scenario, CursorAnchor anchor) throws Exception {
        List<String> ids = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            switch (phase) {
                case "offset_with_count" -> {
                    ps.setInt(1, PAGE_SIZE);
                    ps.setInt(2, scenario.depthOffset());
                }
                case "offset_no_count" -> {
                    ps.setInt(1, PAGE_SIZE + 1);
                    ps.setInt(2, scenario.depthOffset());
                }
                case "cursor_has_next" -> {
                    int idx = 1;
                    if (anchor != null) {
                        ps.setObject(idx++, anchor.updatedAt());
                        ps.setObject(idx++, anchor.id());
                    }
                    ps.setInt(idx, PAGE_SIZE + 1);
                }
                case "count_only" -> {
                    // no parameters
                }
                default -> throw new IllegalArgumentException("Unknown phase: " + phase);
            }
            long bytes = 0;
            try (ResultSet rs = ps.executeQuery()) {
                int cols = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    if (!"count_only".equals(phase)) {
                        String id = rs.getString(1);
                        if (id != null) {
                            ids.add(id);
                        }
                    }
                    for (int c = 1; c <= cols; c++) {
                        String v = rs.getString(c);
                        if (v != null) {
                            bytes += v.length();
                        }
                    }
                }
            }
            consumed = bytes;
        }
        return ids;
    }

    private static void validatePhase(Connection connection, String phase, String sql, Scenario scenario,
                                      CursorAnchor anchor, List<String> expectedIds, boolean expectedHasNext) throws Exception {
        if ("count_only".equals(phase)) {
            return;
        }
        List<String> fetched = executePrepared(connection, phase, sql, scenario, anchor);
        if ("offset_with_count".equals(phase)) {
            if (!fetched.equals(expectedIds)) {
                throw new AssertionError("Mismatch offset_with_count IDs in " + scenario.name());
            }
        } else {
            boolean actualHasNext = fetched.size() > PAGE_SIZE;
            List<String> pageIds = actualHasNext ? fetched.subList(0, PAGE_SIZE) : fetched;
            if (!pageIds.equals(expectedIds) || actualHasNext != expectedHasNext) {
                throw new AssertionError("Mismatch " + phase + " in " + scenario.name()
                        + ": got size=" + fetched.size() + ", expectedIds=" + expectedIds.size()
                        + ", expectedHasNext=" + expectedHasNext);
            }
        }
    }

    private static Sample measure(Connection connection, String phase, String sql, Scenario scenario,
                                  CursorAnchor anchor, int repeats, StringBuilder raw) throws Exception {
        double[] times = new double[repeats];
        int rowsReturned = 0;
        for (int i = 0; i < repeats; i++) {
            long start = System.nanoTime();
            List<String> fetched = executePrepared(connection, phase, sql, scenario, anchor);
            times[i] = (System.nanoTime() - start) / 1_000_000d;
            rowsReturned = fetched.size();
            raw.append(String.format(Locale.ROOT, "%s,%s,%d,%.6f,%d%n", phase, scenario.name(), i + 1, times[i], rowsReturned));
        }
        Arrays.sort(times);
        double mean = Arrays.stream(times).average().orElseThrow();
        double median = times[times.length / 2];
        double p95 = times[Math.max(0, (int) Math.ceil(times.length * 0.95) - 1)];
        return new Sample(mean, median, p95, rowsReturned, 0, 0);
    }

    private static long parseBufferCount(String line, String prefix) {
        int idx = line.indexOf(prefix);
        if (idx < 0) {
            return 0;
        }
        int start = idx + prefix.length();
        int end = start;
        while (end < line.length() && Character.isDigit(line.charAt(end))) {
            end++;
        }
        return end > start ? Long.parseLong(line.substring(start, end)) : 0;
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private static String databaseUrl(String url, String database) {
        int queryStart = url.indexOf('?');
        String address = queryStart < 0 ? url : url.substring(0, queryStart);
        String query = queryStart < 0 ? "" : url.substring(queryStart);
        int lastSlash = address.lastIndexOf('/');
        if (lastSlash <= address.indexOf("://") + 2) {
            throw new IllegalArgumentException("JDBC URL must include /database");
        }
        return address.substring(0, lastSlash + 1) + database + query;
    }

    private static String scalar(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            if (!rs.next()) {
                throw new IllegalStateException(sql);
            }
            return rs.getString(1);
        }
    }
}
