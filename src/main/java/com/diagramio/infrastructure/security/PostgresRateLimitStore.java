package com.diagramio.infrastructure.security;

import com.diagramio.domain.security.RateLimitDecision;
import com.diagramio.domain.security.RateLimitStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Cài đặt giới hạn tần suất fixed-window trên PostgreSQL cho kiến trúc nhiều instance.
 * Mỗi lượt kiểm tra chạy bằng một câu INSERT ... ON CONFLICT DO UPDATE nguyên tử trên auth_rate_limits.
 */
public class PostgresRateLimitStore implements RateLimitStore {

    private static final int MAX_KEY_LENGTH = 255;

    private static final String ACQUIRE_SQL = """
            INSERT INTO auth_rate_limits (rate_key, window_started_at, request_count, expires_at)
            VALUES (?, ?, 1, ?)
            ON CONFLICT (rate_key) DO UPDATE SET
                window_started_at = CASE
                    WHEN auth_rate_limits.expires_at <= EXCLUDED.window_started_at
                        THEN EXCLUDED.window_started_at
                    ELSE auth_rate_limits.window_started_at
                END,
                request_count = CASE
                    WHEN auth_rate_limits.expires_at <= EXCLUDED.window_started_at
                        THEN 1
                    ELSE LEAST(auth_rate_limits.request_count + 1, ?)
                END,
                expires_at = CASE
                    WHEN auth_rate_limits.expires_at <= EXCLUDED.window_started_at
                        THEN EXCLUDED.expires_at
                    ELSE auth_rate_limits.expires_at
                END
            RETURNING request_count, expires_at
            """;

    private static final String DELETE_EXPIRED_BATCH_SQL = """
            DELETE FROM auth_rate_limits
            WHERE rate_key IN (
                SELECT rate_key
                FROM auth_rate_limits
                WHERE expires_at <= ?
                ORDER BY expires_at
                LIMIT ?
            )
            """;

    private final JdbcTemplate jdbcTemplate;
    private final int maxRequests;
    private final Duration windowDuration;
    private final Clock clock;

    public PostgresRateLimitStore(JdbcTemplate jdbcTemplate,
                                  int maxRequests,
                                  Duration windowDuration,
                                  Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        if (maxRequests <= 0 || maxRequests == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("maxRequests must be positive and below Integer.MAX_VALUE");
        }
        if (windowDuration == null || windowDuration.isZero() || windowDuration.isNegative()) {
            throw new IllegalArgumentException("windowDuration must be positive");
        }
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.maxRequests = maxRequests;
        this.windowDuration = windowDuration;
    }

    @Override
    public RateLimitDecision tryAcquire(String key) {
        String normalizedKey = normalizeKey(key);
        Instant now = clock.instant();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime newExpiresUtc = OffsetDateTime.ofInstant(now.plus(windowDuration), ZoneOffset.UTC);
        int countCap = maxRequests + 1;

        AcquireState state = jdbcTemplate.queryForObject(
                ACQUIRE_SQL,
                (rs, rowNum) -> new AcquireState(
                        rs.getInt("request_count"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()),
                normalizedKey,
                nowUtc,
                newExpiresUtc,
                countCap);

        if (state == null) {
            throw new IllegalStateException("PostgreSQL did not return rate limit state");
        }
        if (state.requestCount() <= maxRequests) {
            return RateLimitDecision.allow();
        }
        long retryAfterMs = Duration.between(now, state.expiresAt()).toMillis();
        long retryAfterSec = Math.max(1L, (retryAfterMs + 999L) / 1000L);
        return RateLimitDecision.deny(retryAfterSec);
    }

    @Override
    public int deleteExpiredBefore(Instant cutoff, int batchSize) {
        Objects.requireNonNull(cutoff, "cutoff must not be null");
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        return jdbcTemplate.update(
                DELETE_EXPIRED_BATCH_SQL,
                OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC),
                batchSize);
    }

    static String normalizeKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("rate limit key must not be blank");
        }
        if (key.length() <= MAX_KEY_LENGTH) {
            return key;
        }
        return "sha256:" + sha256Hex(key);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private record AcquireState(int requestCount, Instant expiresAt) {}
}
