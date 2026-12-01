import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** Sequential JDBC benchmark; creates and drops only its own uniquely named database. */
public class DiagramListingBenchmark {
    private static final String METADATA = "id,title,diagram_type,version,is_public,owner_id,updated_by,created_at,updated_at";
    private static final String ORDER = " order by updated_at desc,id desc";
    private static volatile long consumed;

    record Scenario(String name, String predicate, int offset, boolean shares) {}
    enum Kind { PAGE, COUNT, AUXILIARY, COMBINED }
    record Query(String sql, Kind kind) {}
    record Outcome(long bytes, List<String> ids, long total) {}
    record Sample(double meanMs, double medianMs, double p95Ms, long bytes) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: java -cp <postgresql.jar> scripts/performance/DiagramListingBenchmark.java <jdbcUrl> <outputDirectory> [rows=100000] [repeats=30]. Credentials: BENCHMARK_DB_USER/PASSWORD environment variables.");
        }
        String url = args[0];
        Path output = Path.of(args[1]);
        int rows = args.length > 2 ? Integer.parseInt(args[2]) : 100000;
        int repeats = args.length > 3 ? Integer.parseInt(args[3]) : 30;
        if (rows < 1000 || repeats < 5) throw new IllegalArgumentException("rows >= 1000, repeats >= 5 required");
        String currentSql = productionPageSql();
        Files.createDirectories(output);
        String database = "diagram_listing_benchmark_" + UUID.randomUUID().toString().replace("-", "");
        String user = System.getenv().getOrDefault("BENCHMARK_DB_USER", "benchmark");
        String password = System.getenv().getOrDefault("BENCHMARK_DB_PASSWORD", "");
        StringBuilder report = new StringBuilder();
        StringBuilder plans = new StringBuilder();
        StringBuilder csv = new StringBuilder("phase,scenario,sql_statements,mean_ms,median_ms,p95_ms,jdbc_sequences_per_second,returned_text_bytes\n");
        StringBuilder raw = new StringBuilder("phase,scenario,sample,elapsed_ms,returned_text_bytes\n");
        report.append("Measured at UTC: ").append(Instant.now()).append('\n');
        report.append("OS: ").append(System.getProperty("os.name")).append(' ').append(System.getProperty("os.version")).append(' ').append(System.getProperty("os.arch")).append('\n');
        report.append("Java: ").append(System.getProperty("java.version")).append("; JVM visible processors: ").append(Runtime.getRuntime().availableProcessors()).append('\n');
        report.append("Rows: ").append(rows).append("; owner count: 100; heavy owner: first 20%; public: 10%; payload: 8192 ASCII characters in each node; page size: 20\n");
        report.append("Shares: ").append(rows).append(" across first 1000 diagrams (ceil(rows/1000) shares per diagram).\n");
        report.append("Warmup: 10 full sequences per scenario/phase; samples: ").append(repeats).append("; one sequential JDBC connection; warm cache; times include fetching all result columns but exclude connection acquisition, ORM, authentication and HTTP.\n");
        report.append("Phases: old_actual = reconstructed baseline unordered entity pages + duplicate count; old_with_sort = same baseline plus stable sort; current_unindexed = production single CTE at V5; optimized = same production CTE with V6 indexes.\n");
        report.append("Current SQL extracted from src/main/java/com/diagramio/infrastructure/diagram/DiagramRepositoryAdapter.java; synthetic values are literals (not ORM prepared-statement execution).\n");
        report.append("jdbc_sequences_per_second = 1000/mean_ms for one sequential JDBC connection; not HTTP requests/s or concurrent system throughput.\n");
        for (String source : List.of("scripts/performance/DiagramListingBenchmark.java", "src/main/java/com/diagramio/infrastructure/diagram/DiagramRepositoryAdapter.java", "src/main/resources/db/migration/V6__optimize_diagram_listing.sql")) {
            report.append("SHA-256 ").append(source).append(": ").append(sha256(Path.of(source))).append('\n');
        }
        report.append("returned_text_bytes sums UTF-8 lengths of non-null JDBC getString column values; excludes PostgreSQL wire overhead and is not HTTP response size.\n");
        // The supplied database is used only for CREATE/DROP DATABASE, never seeded.
        try (Connection admin = DriverManager.getConnection(url, user, password)) {
            try (Statement create = admin.createStatement()) {
                create.execute("create database " + database);
            }
            try (Connection connection = DriverManager.getConnection(databaseUrl(url, database), user, password);
                    Statement statement = connection.createStatement()) {
                statement.execute("create schema " + database);
                statement.execute("set search_path to " + database + ",public");
                report.append("PostgreSQL: ").append(scalar(statement, "select version()")).append('\n');
                for (String setting : List.of("shared_buffers", "work_mem", "effective_cache_size", "max_parallel_workers_per_gather", "jit")) {
                    report.append(setting).append(": ").append(scalar(statement, "show " + setting)).append('\n');
                }
                for (String migration : List.of("V1__create_tables.sql", "V2__seed_sample_user.sql", "V3__create_refresh_tokens.sql", "V4__add_share_expiry.sql", "V5__add_token_family_and_revocation_to_refresh_tokens.sql")) {
                    statement.execute(Files.readString(Path.of("src/main/resources/db/migration", migration), StandardCharsets.UTF_8));
                }
                statement.execute("insert into users(id,username,email,password_hash) select md5('owner'||g)::uuid,'bench'||g,'bench'||g||'@invalid','unused' from generate_series(1,100) g");
                String seed = "with payload as (select string_agg(md5(k::text),'') txt from generate_series(1,256) k) "
                        + "insert into diagrams(id,title,diagram_type,data,version,is_public,owner_id,updated_by,created_at,updated_at) "
                        + "select md5(g::text)::uuid,case when g%101=0 then 'Needle Invoice '||g else 'Model '||g end,"
                        + "case when g%2=0 then 'UML' else 'ERD' end,jsonb_build_object('nodes',jsonb_build_array(jsonb_build_object('id',g,'payload',payload.txt)),'edges','[]'::jsonb),"
                        + "1,g%10=0,md5('owner'||case when g<=" + rows / 5 + " then 1 else 2+g%99 end)::uuid,null,"
                        + "timestamptz '2026-11-24 00:00:00+00'+(g/5)*interval '1 second',timestamptz '2026-11-24 00:00:00+00'+(g/5)*interval '1 second' "
                        + "from generate_series(1," + rows + ") g cross join payload";
                long seedStart = System.nanoTime();
                statement.execute(seed);
                statement.execute("insert into diagram_shares(id,diagram_id,share_token,role) select md5('share'||g)::uuid,md5((1+(g-1)%1000)::text)::uuid,md5('token'||g),'view' from generate_series(1," + rows + ") g");
                vacuum(statement);
                report.append("Seed seconds: ").append((System.nanoTime() - seedStart) / 1_000_000_000d).append('\n');
                report.append("Baseline diagrams relation bytes: ").append(scalar(statement, "select pg_total_relation_size('diagrams')")).append('\n');
                report.append("Baseline shares relation bytes: ").append(scalar(statement, "select pg_total_relation_size('diagram_shares')")).append('\n');
                report.append("Mean JSON text bytes: ").append(scalar(statement, "select avg(octet_length(data::text)) from diagrams")).append('\n');
                List<Scenario> scenarios = List.of(
                        new Scenario("owner", "owner_id=md5('owner1')::uuid", 0, false),
                        new Scenario("owner_type", "owner_id=md5('owner1')::uuid and diagram_type='UML'", 0, false),
                        new Scenario("owner_title", "owner_id=md5('owner1')::uuid and upper(title) like upper('%Needle%') escape '!'", 0, false),
                        new Scenario("owner_type_title", "owner_id=md5('owner1')::uuid and diagram_type='UML' and upper(title) like upper('%Needle%') escape '!'", 0, false),
                        new Scenario("public", "is_public=true", 0, false),
                        new Scenario("owner_deep_page", "owner_id=md5('owner1')::uuid", rows / 10, false),
                        new Scenario("owner_empty_page", "owner_id=md5('owner1')::uuid", rows, false),
                        new Scenario("owner_no_match", "owner_id=md5('owner1')::uuid and upper(title) like upper('%AbsentTitle%') escape '!'", 0, false),
                        new Scenario("public_empty_page", "is_public=true", rows, false),
                        new Scenario("shares_by_diagram", "diagram_id=md5('1')::uuid", 0, true));
                for (String phase : List.of("old_actual", "old_with_sort", "current_unindexed", "optimized")) {
                    if (phase.equals("optimized")) {
                        long indexStart = System.nanoTime();
                        statement.execute(Files.readString(Path.of("src/main/resources/db/migration/V6__optimize_diagram_listing.sql"), StandardCharsets.UTF_8));
                        report.append("V6 migration seconds: ").append((System.nanoTime() - indexStart) / 1_000_000_000d).append('\n');
                        vacuum(statement);
                        report.append("Optimized diagrams relation bytes: ").append(scalar(statement, "select pg_total_relation_size('diagrams')")).append('\n');
                        report.append("Optimized shares relation bytes: ").append(scalar(statement, "select pg_total_relation_size('diagram_shares')")).append('\n');
                        try (ResultSet indexes = statement.executeQuery("select indexname,indexdef from pg_indexes where schemaname='" + database + "' and tablename in ('diagrams','diagram_shares') order by indexname")) {
                            while (indexes.next()) report.append(indexes.getString(1)).append(": ").append(indexes.getString(2)).append('\n');
                        }
                    }
                    for (Scenario scenario : scenarios) {
                        // Share lookup is unchanged in all phases; measuring it only before/after
                        // V6 avoids presenting redundant copies as distinct optimizations.
                        if (scenario.shares() && !phase.equals("current_unindexed") && !phase.equals("optimized")) continue;
                        String table = scenario.shares() ? "diagram_shares" : "diagrams";
                        long total = Long.parseLong(scalar(statement, "select count(*) from " + table + " where " + scenario.predicate()));
                        List<Query> queries = sequence(phase, scenario, total, currentSql);
                        validate(statement, phase, scenario, total, execute(statement, queries));
                        for (int i = 0; i < 10; i++) execute(statement, queries);
                        Sample sample = measure(statement, queries, repeats, phase, scenario.name(), raw);
                        csv.append(String.format(Locale.ROOT, "%s,%s,%d,%.3f,%.3f,%.3f,%.3f,%d%n", phase, scenario.name(), queries.size(), sample.meanMs(), sample.medianMs(), sample.p95Ms(), 1000 / sample.meanMs(), sample.bytes()));
                        plans.append("\n=== ").append(phase).append(" / ").append(scenario.name()).append(" ===\n");
                        for (Query query : queries) {
                            plans.append(query.sql()).append(";\n");
                            try (ResultSet rs = statement.executeQuery("explain (analyze,buffers,settings,format text) " + query.sql())) {
                                while (rs.next()) plans.append(rs.getString(1)).append('\n');
                            }
                        }
                        System.out.printf(Locale.ROOT, "%s %s (%d SQL) median %.3f ms p95 %.3f ms%n", phase, scenario.name(), queries.size(), sample.medianMs(), sample.p95Ms());
                    }
                }
                report.append("Validated actual measured first-query IDs and totals against independent count/order queries for every scenario/phase. Sorted phases match exact ordered IDs; old_actual checks filtered membership, unique IDs and page size only because baseline has no ordering guarantee. Shares match the exact ID set.\n");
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

    private static String productionPageSql() throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/diagramio/infrastructure/diagram/DiagramRepositoryAdapter.java"));
        var matcher = Pattern.compile("String sql = \"\"\"(.*?)\"\"\"\\.formatted\\(filter\\);", Pattern.DOTALL).matcher(source);
        if (!matcher.find()) throw new IllegalStateException("Cannot locate production page SQL; update benchmark extractor after changing the adapter.");
        return matcher.group(1).replace("{h-schema}", "").stripIndent().trim();
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private static void vacuum(Statement statement) throws Exception {
        statement.execute("vacuum (analyze) diagrams");
        statement.execute("vacuum (analyze) diagram_shares");
    }

    private static String databaseUrl(String url, String database) {
        int queryStart = url.indexOf('?');
        String address = queryStart < 0 ? url : url.substring(0, queryStart);
        String query = queryStart < 0 ? "" : url.substring(queryStart);
        int lastSlash = address.lastIndexOf('/');
        if (lastSlash <= address.indexOf("://") + 2) throw new IllegalArgumentException("JDBC URL must include /database");
        return address.substring(0, lastSlash + 1) + database + query;
    }

    private static List<Query> sequence(String phase, Scenario scenario, long total, String currentSql) {
        if (scenario.shares()) return List.of(new Query("select id,diagram_id,share_token,role,created_at,expires_at from diagram_shares where " + scenario.predicate(), Kind.PAGE));
        if (phase.equals("current_unindexed") || phase.equals("optimized")) {
            return List.of(new Query(currentSql.formatted(scenario.predicate()).replace(":size", "20").replace(":offset", Integer.toString(scenario.offset())), Kind.COMBINED));
        }
        String where = " from diagrams where " + scenario.predicate();
        String page = " offset " + scenario.offset() + " rows fetch first 20 rows only";
        String count = "select count(id)" + where;
        String order = phase.equals("old_with_sort") ? ORDER : "";
        List<Query> queries = new ArrayList<>();
        queries.add(new Query("select " + METADATA + ",data" + where + order + page, Kind.PAGE));
        long returned = Math.max(0, Math.min(20, total - scenario.offset()));
        if (returned == 20 || (scenario.offset() > 0 && returned == 0)) queries.add(new Query(count, Kind.COUNT));
        queries.add(new Query("select " + METADATA + ",data" + where + " offset 0 rows fetch first 1 rows only", Kind.AUXILIARY));
        if (total > 0) queries.add(new Query(count, Kind.COUNT));
        return queries;
    }

    private static void validate(Statement statement, String phase, Scenario scenario, long total, Outcome actual) throws Exception {
        String table = scenario.shares() ? "diagram_shares" : "diagrams";
        List<String> expected = new ArrayList<>();
        String orderedPage = scenario.shares() ? " order by id" : ORDER + " offset " + scenario.offset() + " rows fetch first 20 rows only";
        try (ResultSet rs = statement.executeQuery("select id from " + table + " where " + scenario.predicate() + orderedPage)) {
            while (rs.next()) expected.add(rs.getString(1));
        }
        if (actual.total() != total || actual.ids().size() != expected.size() || new HashSet<>(actual.ids()).size() != actual.ids().size()) {
            throw new AssertionError("Wrong actual page/count: " + phase + "/" + scenario.name());
        }
        if (scenario.shares()) {
            if (!new HashSet<>(actual.ids()).equals(new HashSet<>(expected))) throw new AssertionError("Wrong share IDs");
        } else if (!phase.equals("old_actual")) {
            if (!actual.ids().equals(expected)) throw new AssertionError("Wrong ordered IDs: " + phase + "/" + scenario.name());
        } else if (!actual.ids().isEmpty()) {
            String ids = "'" + String.join("','", actual.ids()) + "'";
            long matching = Long.parseLong(scalar(statement, "select count(*) from diagrams where " + scenario.predicate() + " and id in (" + ids + ")"));
            if (matching != actual.ids().size()) throw new AssertionError("Wrong baseline filter membership");
        }
    }

    private static Sample measure(Statement statement, List<Query> queries, int repeats, String phase, String scenario, StringBuilder raw) throws Exception {
        double[] times = new double[repeats];
        long bytes = 0;
        for (int i = 0; i < repeats; i++) {
            long start = System.nanoTime();
            bytes = execute(statement, queries).bytes();
            times[i] = (System.nanoTime() - start) / 1_000_000d;
            raw.append(String.format(Locale.ROOT, "%s,%s,%d,%.6f,%d%n", phase, scenario, i + 1, times[i], bytes));
        }
        Arrays.sort(times);
        return new Sample(Arrays.stream(times).average().orElseThrow(), times[times.length / 2], times[Math.max(0, (int) Math.ceil(times.length * .95) - 1)], bytes);
    }

    private static Outcome execute(Statement statement, List<Query> queries) throws Exception {
        long bytes = 0;
        long total = 0;
        List<String> ids = new ArrayList<>();
        for (Query query : queries) {
            try (ResultSet rs = statement.executeQuery(query.sql())) {
                int columns = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    if (query.kind() == Kind.PAGE || query.kind() == Kind.COMBINED) {
                        String id = rs.getString(1);
                        if (id != null) ids.add(id);
                    }
                    if (query.kind() == Kind.COUNT) total = rs.getLong(1);
                    if (query.kind() == Kind.COMBINED) total = rs.getLong("total");
                    for (int c = 1; c <= columns; c++) {
                        String value = rs.getString(c);
                        if (value != null) bytes += value.getBytes(StandardCharsets.UTF_8).length;
                    }
                }
            }
        }
        if (queries.size() == 1 && queries.getFirst().kind() == Kind.PAGE) total = ids.size();
        consumed = bytes;
        return new Outcome(bytes, ids, total);
    }

    private static String scalar(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            if (!rs.next()) throw new IllegalStateException(sql);
            return rs.getString(1);
        }
    }
}
