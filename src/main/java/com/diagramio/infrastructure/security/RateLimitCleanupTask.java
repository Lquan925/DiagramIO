package com.diagramio.infrastructure.security;

import com.diagramio.domain.security.RateLimitStore;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Tác vụ định kỳ dọn các bản ghi rate limit đã hết hạn theo từng lô nhỏ. */
public class RateLimitCleanupTask {

    private static final Logger log = LoggerFactory.getLogger(RateLimitCleanupTask.class);

    private final RateLimitStore rateLimitStore;
    private final int batchSize;
    private final int maxBatchesPerRun;
    private final Clock clock;

    public RateLimitCleanupTask(RateLimitStore rateLimitStore,
                                int batchSize,
                                int maxBatchesPerRun,
                                Clock clock) {
        this.rateLimitStore = Objects.requireNonNull(rateLimitStore, "rateLimitStore must not be null");
        if (batchSize <= 0 || maxBatchesPerRun <= 0) {
            throw new IllegalArgumentException("batchSize and maxBatchesPerRun must be positive");
        }
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Scheduled(cron = "${cleanup.rate-limits.cron:0 */10 * * * *}")
    public int cleanUpExpiredEntries() {
        return cleanUpExpiredEntries(clock.instant());
    }

    public int cleanUpExpiredEntries(Instant cutoff) {
        int totalDeleted = 0;
        for (int batch = 0; batch < maxBatchesPerRun; batch++) {
            int deleted = rateLimitStore.deleteExpiredBefore(cutoff, batchSize);
            totalDeleted += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        if (totalDeleted > 0) {
            log.debug("Cleaned up {} expired auth rate limit entries", totalDeleted);
        }
        return totalDeleted;
    }
}
