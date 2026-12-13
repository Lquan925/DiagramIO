package com.diagramio.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.security.RateLimitDecision;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class PostgresRateLimitStoreTest {

    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");

    private JdbcTemplate jdbcTemplate;
    private PostgresRateLimitStore store;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        store = new PostgresRateLimitStore(jdbcTemplate, 3, Duration.ofSeconds(60), clock);
    }

    @Test
    void validatesConstructorArgumentsAndKeys() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        assertThatThrownBy(() -> new PostgresRateLimitStore(null, 3, Duration.ofSeconds(60), clock))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new PostgresRateLimitStore(jdbcTemplate, 0, Duration.ofSeconds(60), clock))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PostgresRateLimitStore(jdbcTemplate, Integer.MAX_VALUE, Duration.ofSeconds(60), clock))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PostgresRateLimitStore(jdbcTemplate, 3, Duration.ZERO, clock))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.tryAcquire("  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.deleteExpiredBefore(NOW, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void allowsWhenReturnedCountIsWithinLimit() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getInt("request_count")).thenReturn(3);
        when(rs.getObject("expires_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW.plusSeconds(60), ZoneOffset.UTC));

        when(jdbcTemplate.queryForObject(
                anyString(),
                any(RowMapper.class),
                eq("198.51.100.1:/api/v1/auth/login"),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)),
                eq(OffsetDateTime.ofInstant(NOW.plusSeconds(60), ZoneOffset.UTC)),
                eq(4)))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    return mapper.mapRow(rs, 0);
                });

        RateLimitDecision decision = store.tryAcquire("198.51.100.1:/api/v1/auth/login");

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.retryAfterSeconds()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void deniesWithCeilingRetryAfterWhenLimitExceeded() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getInt("request_count")).thenReturn(4);
        when(rs.getObject("expires_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(NOW.plusMillis(15_200), ZoneOffset.UTC));

        when(jdbcTemplate.queryForObject(
                anyString(),
                any(RowMapper.class),
                eq("client-1"),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)),
                eq(OffsetDateTime.ofInstant(NOW.plusSeconds(60), ZoneOffset.UTC)),
                eq(4)))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    return mapper.mapRow(rs, 0);
                });

        RateLimitDecision decision = store.tryAcquire("client-1");

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterSeconds()).isEqualTo(16L);
    }

    @Test
    void hashesKeysExceedingColumnLengthDeterministically() {
        String shortKey = "127.0.0.1:/api/v1/auth/login";
        assertThat(PostgresRateLimitStore.normalizeKey(shortKey)).isEqualTo(shortKey);

        String longKey = "a".repeat(300);
        String hashed = PostgresRateLimitStore.normalizeKey(longKey);
        assertThat(hashed).startsWith("sha256:").hasSize(71);
        assertThat(PostgresRateLimitStore.normalizeKey(longKey)).isEqualTo(hashed);
    }

    @Test
    void deletesExpiredEntriesWithUtcCutoffAndBatchSize() {
        when(jdbcTemplate.update(anyString(), any(OffsetDateTime.class), eq(250))).thenReturn(12);

        int deleted = store.deleteExpiredBefore(NOW, 250);

        assertThat(deleted).isEqualTo(12);
        verify(jdbcTemplate).update(
                anyString(),
                eq(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)),
                eq(250));
    }
}
