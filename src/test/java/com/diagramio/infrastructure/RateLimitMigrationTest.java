package com.diagramio.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Kiểm tra nâng schema Flyway từ V6 lên V7 tạo bảng auth_rate_limits và giữ nguyên dữ liệu cũ. */
@Testcontainers(disabledWithoutDocker = true)
class RateLimitMigrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Test
    void upgradingFromV6CreatesAuthRateLimitsTableWithoutChangingExistingData() {
        migrateTo("6");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));

        UUID ownerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID diagramId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO diagrams (id, title, diagram_type, owner_id, data, version, is_public)
                VALUES (?, 'Pre-V7 Diagram', 'UML', ?, '{"nodes":[],"edges":[]}', 3, true)
                """, diagramId, ownerId);

        assertThat(migrateTo("7")).isEqualTo(1);
        assertThat(migrateTo("7")).isZero();

        String storedTitle = jdbc.queryForObject(
                "SELECT title FROM diagrams WHERE id = ?", String.class, diagramId);
        assertThat(storedTitle).isEqualTo("Pre-V7 Diagram");

        String tableExists = jdbc.queryForObject(
                "SELECT to_regclass('public.auth_rate_limits')::text", String.class);
        assertThat(tableExists).isEqualTo("auth_rate_limits");

        String indexDef = jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'idx_auth_rate_limits_expires_at'",
                String.class);
        assertThat(indexDef).contains("ON public.auth_rate_limits USING btree (expires_at)");
    }

    private int migrateTo(String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .target(target)
                .load()
                .migrate()
                .migrationsExecuted;
    }
}
