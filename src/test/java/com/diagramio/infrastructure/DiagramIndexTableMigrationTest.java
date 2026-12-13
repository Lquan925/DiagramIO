package com.diagramio.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Kiểm tra migration V8 (Index Table diagram_index):
 * backfill từ V7, không chứa cột JSONB data, đủ 4 covering/GIN indexes và trigger đồng bộ nguyên tử.
 */
@Testcontainers(disabledWithoutDocker = true)
class DiagramIndexTableMigrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Test
    void upgradingFromV7CreatesSlimCoveringIndexTableAndKeepsItAtomicallySynchronized() throws Exception {
        migrateTo("public", "7");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        UUID ownerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID preV8Id = UUID.randomUUID();
        String largeJson = "{\"nodes\":[{\"id\":\"n1\",\"label\":\"" + "x".repeat(65_536) + "\"}],\"edges\":[]}";
        jdbc.update("""
                INSERT INTO diagrams (id, title, diagram_type, data, version, is_public, owner_id, updated_by)
                VALUES (?, 'Pre-V8 Orders', 'ERD', CAST(? AS jsonb), 4, TRUE, ?, ?)
                """, preV8Id, largeJson, ownerId, ownerId);

        assertThat(migrateTo("public", "8")).isEqualTo(1);
        assertThat(migrateTo("public", "8")).isZero();

        // 1. Bảng chỉ mục mỏng: tuyệt đối không có cột JSONB data
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'diagram_index' AND column_name = 'data'
                """, Integer.class)).isZero();

        // 2. Dữ liệu trước V8 được backfill đầy đủ
        Map<String, Object> backfilled = jdbc.queryForMap(
                "SELECT id, title, diagram_type, version, is_public, owner_id, updated_by FROM diagram_index WHERE id = ?",
                preV8Id);
        assertThat(backfilled)
                .containsEntry("id", preV8Id)
                .containsEntry("title", "Pre-V8 Orders")
                .containsEntry("diagram_type", "ERD")
                .containsEntry("version", 4)
                .containsEntry("is_public", true)
                .containsEntry("owner_id", ownerId)
                .containsEntry("updated_by", ownerId);

        // 3. Đủ 4 covering/GIN indexes hợp lệ trên diagram_index
        assertThat(indexDef(jdbc, "idx_diagram_index_owner_updated_id"))
                .contains("USING btree (owner_id, updated_at DESC, id DESC)")
                .contains("INCLUDE (title, diagram_type, version, is_public, updated_by, created_at)");
        assertThat(indexDef(jdbc, "idx_diagram_index_owner_type_updated_id"))
                .contains("USING btree (owner_id, diagram_type, updated_at DESC, id DESC)")
                .contains("INCLUDE (title, version, is_public, updated_by, created_at)");
        assertThat(indexDef(jdbc, "idx_diagram_index_public_updated_id"))
                .contains("USING btree (updated_at DESC, id DESC)")
                .contains("INCLUDE (title, diagram_type, version, is_public, owner_id, updated_by, created_at)")
                .contains("WHERE (is_public = true)");
        assertThat(indexDef(jdbc, "idx_diagram_index_title_upper_trgm"))
                .contains("USING gin", "gin_trgm_ops");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname IN (
                    'idx_diagram_index_owner_updated_id',
                    'idx_diagram_index_owner_type_updated_id',
                    'idx_diagram_index_public_updated_id',
                    'idx_diagram_index_title_upper_trgm'
                ) AND i.indisvalid AND i.indisready
                """, Integer.class)).isEqualTo(4);

        // 4. Trigger đồng bộ tức thời khi INSERT / UPDATE metadata / UPDATE chỉ data / ROLLBACK / DELETE
        UUID liveId = UUID.randomUUID();
        Timestamp t1 = Timestamp.from(Instant.parse("2026-12-13T01:00:00Z"));
        Timestamp t2 = Timestamp.from(Instant.parse("2026-12-13T02:00:00Z"));
        jdbc.update("""
                INSERT INTO diagrams (id, title, diagram_type, data, version, is_public, owner_id, created_at, updated_at)
                VALUES (?, 'Live V1', 'UML', '{"nodes":[],"edges":[]}'::jsonb, 1, FALSE, ?, ?, ?)
                """, liveId, ownerId, t1, t1);
        assertThat(jdbc.queryForMap("SELECT title, diagram_type, version, is_public FROM diagram_index WHERE id = ?", liveId))
                .containsEntry("title", "Live V1")
                .containsEntry("diagram_type", "UML")
                .containsEntry("version", 1)
                .containsEntry("is_public", false);

        jdbc.update("""
                UPDATE diagrams SET title = 'Live V2', diagram_type = 'ERD', version = 2, is_public = TRUE, updated_at = ?
                WHERE id = ?
                """, t2, liveId);
        assertThat(jdbc.queryForMap("SELECT title, diagram_type, version, is_public FROM diagram_index WHERE id = ?", liveId))
                .containsEntry("title", "Live V2")
                .containsEntry("diagram_type", "ERD")
                .containsEntry("version", 2)
                .containsEntry("is_public", true);

        // Cập nhật chỉ cột JSONB data không làm sai lệch bảng chỉ mục
        jdbc.update("UPDATE diagrams SET data = '{\"nodes\":[{\"id\":\"only-data\"}],\"edges\":[]}'::jsonb WHERE id = ?", liveId);
        assertThat(jdbc.queryForObject("SELECT title FROM diagram_index WHERE id = ?", String.class, liveId))
                .isEqualTo("Live V2");

        // Rollback giao dịch trên diagrams cũng rollback luôn thay đổi ở diagram_index
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (var ps = conn.prepareStatement("UPDATE diagrams SET title = 'Rolled Back', version = 99 WHERE id = ?")) {
                ps.setObject(1, liveId);
                ps.executeUpdate();
            }
            conn.rollback();
        }
        assertThat(jdbc.queryForMap("SELECT title, version FROM diagram_index WHERE id = ?", liveId))
                .containsEntry("title", "Live V2")
                .containsEntry("version", 2);

        // Xóa trên diagrams xóa luôn dòng tương ứng trên diagram_index
        jdbc.update("DELETE FROM diagrams WHERE id = ?", liveId);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM diagram_index WHERE id = ?", Integer.class, liveId))
                .isZero();
    }

    @Test
    void triggerSynchronizesCorrectSchemaWhenConnectionUsesDefaultSearchPath() {
        String customSchema = "index_table_custom_" + UUID.randomUUID().toString().replace("-", "");
        migrateTo(customSchema, "8");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));

        UUID ownerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID diagramId = UUID.randomUUID();
        jdbc.update("INSERT INTO " + customSchema + ".diagrams (id, title, diagram_type, is_public, owner_id) "
                + "VALUES (?, 'Custom Schema Diagram', 'UML', TRUE, ?)", diagramId, ownerId);

        assertThat(jdbc.queryForObject(
                "SELECT title FROM " + customSchema + ".diagram_index WHERE id = ?", String.class, diagramId))
                .isEqualTo("Custom Schema Diagram");

        jdbc.update("DELETE FROM " + customSchema + ".diagrams WHERE id = ?", diagramId);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM " + customSchema + ".diagram_index WHERE id = ?", Integer.class, diagramId))
                .isZero();
    }

    private int migrateTo(String schema, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .defaultSchema(schema)
                .target(target)
                .load()
                .migrate()
                .migrationsExecuted;
    }

    private String indexDef(JdbcTemplate jdbc, String indexName) {
        return jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = ?",
                String.class, indexName);
    }
}
