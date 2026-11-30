package com.diagramio.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Exercises an existing V5 database, rather than only creating the latest schema. */
@Testcontainers(disabledWithoutDocker = true)
class DiagramListingMigrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Test
    void upgradingFromV5AddsUsableIndexesWithoutChangingExistingData() {
        migrateTo("5");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        UUID ownerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID diagramId = UUID.randomUUID();
        UUID tokenId = UUID.randomUUID();
        UUID familyId = UUID.randomUUID();
        Timestamp expiresAt = Timestamp.from(Instant.parse("2030-01-01T00:00:00Z"));
        Timestamp revokedAt = Timestamp.from(Instant.parse("2026-01-01T00:00:00Z"));
        jdbc.update("""
                insert into diagrams (id, title, diagram_type, owner_id, data, version, is_public)
                values (?, 'Existing Invoice', 'ERD', ?, '{"nodes":[{"id":"kept"}],"edges":[]}', 7, true)
                """, diagramId, ownerId);
        jdbc.update("""
                insert into diagram_shares (id, diagram_id, share_token, role, expires_at)
                values (?, ?, 'legacy-no-expiry', 'view', null), (?, ?, 'expiring-link', 'edit', ?)
                """, UUID.randomUUID(), diagramId, UUID.randomUUID(), diagramId, expiresAt);
        jdbc.update("""
                insert into diagram_versions (id, diagram_id, version_number, data, note, created_by)
                values (?, ?, 1, '{"nodes":[],"edges":[]}', 'Existing snapshot', ?)
                """, UUID.randomUUID(), diagramId, ownerId);
        jdbc.update("""
                insert into refresh_tokens (id, user_id, token_hash, expires_at, revoked, family_id, revoked_at)
                values (?, ?, ?, ?, true, ?, ?)
                """, tokenId, ownerId, "a".repeat(64), expiresAt, familyId, revokedAt);

        Map<String, Object> diagramBefore = diagram(jdbc, diagramId);
        List<Map<String, Object>> sharesBefore = shares(jdbc, diagramId);
        Map<String, Object> versionBefore = version(jdbc, diagramId);
        Map<String, Object> tokenBefore = jdbc.queryForMap("select * from refresh_tokens where id = ?", tokenId);

        assertThat(migrateTo("6")).isEqualTo(1);

        assertThat(diagram(jdbc, diagramId)).isEqualTo(diagramBefore);
        assertThat(shares(jdbc, diagramId)).isEqualTo(sharesBefore);
        assertThat(version(jdbc, diagramId)).isEqualTo(versionBefore);
        assertThat(jdbc.queryForMap("select * from refresh_tokens where id = ?", tokenId)).isEqualTo(tokenBefore);
        assertThat(indexDefinition(jdbc, "idx_diagrams_owner_updated_id"))
                .contains("USING btree (owner_id, updated_at DESC, id DESC)");
        assertThat(indexDefinition(jdbc, "idx_diagrams_owner_type_updated_id"))
                .contains("USING btree (owner_id, diagram_type, updated_at DESC, id DESC)");
        assertThat(indexDefinition(jdbc, "idx_diagrams_public_updated_id"))
                .contains("USING btree (updated_at DESC, id DESC)", "WHERE (is_public = true)");
        assertThat(indexDefinition(jdbc, "idx_diagrams_title_upper_trgm"))
                .contains("USING gin", "upper((title)::text)", "gin_trgm_ops");
        assertThat(indexDefinition(jdbc, "idx_diagram_shares_diagram_id"))
                .contains("ON public.diagram_shares USING btree (diagram_id)");
        assertThat(jdbc.queryForObject("""
                select count(*) from pg_indexes where schemaname = 'public' and indexname = 'idx_diagrams_owner'
                """, Integer.class)).isZero();
        assertThat(jdbc.queryForObject("""
                select n.nspname from pg_extension e join pg_namespace n on n.oid = e.extnamespace
                where e.extname = 'pg_trgm'
                """, String.class)).isEqualTo("public");
        assertThat(jdbc.queryForObject("""
                select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid
                where c.relname in ('idx_diagrams_owner_updated_id', 'idx_diagrams_owner_type_updated_id',
                    'idx_diagrams_public_updated_id', 'idx_diagrams_title_upper_trgm', 'idx_diagram_shares_diagram_id')
                    and i.indisvalid and i.indisready
                """, Integer.class)).isEqualTo(5);

        // Flyway must recognize the upgrade as already applied, with unchanged checksums.
        assertThat(migrateTo("6")).isZero();

        // The new FK lookup index must preserve the existing cascade semantics.
        assertThat(jdbc.update("delete from diagrams where id = ?", diagramId)).isEqualTo(1);
        assertThat(shares(jdbc, diagramId)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from diagram_versions where diagram_id = ?",
                Integer.class, diagramId)).isZero();
        assertThat(jdbc.queryForMap("select * from refresh_tokens where id = ?", tokenId)).isEqualTo(tokenBefore);
    }

    private int migrateTo(String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .target(target).load().migrate().migrationsExecuted;
    }

    private Map<String, Object> diagram(JdbcTemplate jdbc, UUID id) {
        return jdbc.queryForMap("""
                select id, title, diagram_type, data::text, version, is_public, owner_id,
                    updated_by, created_at, updated_at from diagrams where id = ?
                """, id);
    }

    private List<Map<String, Object>> shares(JdbcTemplate jdbc, UUID diagramId) {
        return jdbc.queryForList("select * from diagram_shares where diagram_id = ? order by share_token", diagramId);
    }

    private Map<String, Object> version(JdbcTemplate jdbc, UUID diagramId) {
        return jdbc.queryForMap("""
                select id, diagram_id, version_number, data::text, note, created_by, created_at
                from diagram_versions where diagram_id = ?
                """, diagramId);
    }

    private String indexDefinition(JdbcTemplate jdbc, String indexName) {
        return jdbc.queryForObject("select indexdef from pg_indexes where schemaname = 'public' and indexname = ?",
                String.class, indexName);
    }
}
