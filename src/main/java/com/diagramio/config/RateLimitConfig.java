package com.diagramio.config;

import com.diagramio.domain.security.RateLimitStore;
import com.diagramio.infrastructure.security.PostgresRateLimitStore;
import com.diagramio.infrastructure.security.RateLimitCleanupTask;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Lắp ghép bộ đếm rate limit dùng chung trên PostgreSQL và tác vụ dọn bản ghi hết hạn. */
@Configuration
@ConditionalOnProperty(name = "rate-limit.auth.store", havingValue = "postgres", matchIfMissing = true)
public class RateLimitConfig {

    @Bean
    public RateLimitStore rateLimitStore(
            JdbcTemplate jdbcTemplate,
            Clock clock,
            @Value("${rate-limit.auth.max-requests:10}") int maxRequests,
            @Value("${rate-limit.auth.window-seconds:60}") long windowSeconds) {
        return new PostgresRateLimitStore(
                jdbcTemplate,
                maxRequests,
                Duration.ofSeconds(windowSeconds),
                clock);
    }

    @Bean
    public RateLimitCleanupTask rateLimitCleanupTask(
            RateLimitStore rateLimitStore,
            Clock clock,
            @Value("${cleanup.rate-limits.batch-size:1000}") int batchSize,
            @Value("${cleanup.rate-limits.max-batches:10}") int maxBatchesPerRun) {
        return new RateLimitCleanupTask(rateLimitStore, batchSize, maxBatchesPerRun, clock);
    }
}
