package com.diagramio.domain.security;

import java.time.Instant;

/** Cổng lưu trữ bộ đếm giới hạn tần suất dùng chung cho nhiều instance. */
public interface RateLimitStore {

    RateLimitDecision tryAcquire(String key);

    int deleteExpiredBefore(Instant cutoff, int batchSize);
}
