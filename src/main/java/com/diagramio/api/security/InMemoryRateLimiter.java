package com.diagramio.api.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thuật toán Sliding Window Log in-memory kiểm soát tần suất gọi API theo từng khóa (key).
 * Sử dụng Caffeine Cache để giới hạn số lượng key tối đa và tự động dọn các key đã hết cửa sổ trượt.
 * Đảm bảo thread-safe và hỗ trợ đồng hồ (Clock) tùy biến cho việc kiểm thử.
 */
public class InMemoryRateLimiter implements RateLimiter {

    public static final long DEFAULT_MAX_KEYS = 10_000L;

    private final int maxRequests;
    private final Duration windowDuration;
    private final Clock clock;
    private final Cache<String, Deque<Long>> requestLogs;

    public InMemoryRateLimiter(int maxRequests, Duration windowDuration) {
        this(maxRequests, windowDuration, DEFAULT_MAX_KEYS, Clock.systemUTC());
    }

    public InMemoryRateLimiter(int maxRequests, Duration windowDuration, Clock clock) {
        this(maxRequests, windowDuration, DEFAULT_MAX_KEYS, clock);
    }

    public InMemoryRateLimiter(int maxRequests, Duration windowDuration, long maxKeys) {
        this(maxRequests, windowDuration, maxKeys, Clock.systemUTC());
    }

    public InMemoryRateLimiter(int maxRequests, Duration windowDuration, long maxKeys, Clock clock) {
        if (maxRequests <= 0) {
            throw new IllegalArgumentException("maxRequests must be positive");
        }
        if (windowDuration == null || windowDuration.isNegative() || windowDuration.isZero()) {
            throw new IllegalArgumentException("windowDuration must be positive");
        }
        if (maxKeys <= 0) {
            throw new IllegalArgumentException("maxKeys must be positive");
        }
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.maxRequests = maxRequests;
        this.windowDuration = windowDuration;
        long baseMillis = clock.millis();
        this.requestLogs = Caffeine.newBuilder()
                .maximumSize(maxKeys)
                .expireAfterAccess(windowDuration)
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis() - baseMillis))
                .build();
    }

    @Override
    public RateLimitResult tryAcquire(String key) {
        long now = clock.millis();
        long windowStart = now - windowDuration.toMillis();
        AtomicReference<RateLimitResult> result = new AtomicReference<>();

        requestLogs.asMap().compute(key, (k, existing) -> {
            Deque<Long> timestamps = existing != null ? existing : new ArrayDeque<>();
            // Loại bỏ các mốc thời gian đã trôi ra ngoài cửa sổ trượt
            while (!timestamps.isEmpty() && timestamps.peekFirst() <= windowStart) {
                timestamps.pollFirst();
            }

            if (timestamps.size() < maxRequests) {
                timestamps.addLast(now);
                result.set(RateLimitResult.allow());
                return timestamps;
            }

            // Tính toán thời gian tối thiểu cần chờ cho đến khi lượt gọi cũ nhất hết hiệu lực
            long oldest = timestamps.peekFirst();
            long retryAfterMs = (oldest + windowDuration.toMillis()) - now;
            long retryAfterSec = Math.max(1, (retryAfterMs + 999) / 1000);
            result.set(RateLimitResult.deny(retryAfterSec));
            return timestamps;
        });

        return result.get();
    }

    /** Chạy bảo trì cache đồng bộ để dọn ngay các key hết hạn hoặc vượt ngưỡng. */
    public void cleanUp() {
        requestLogs.cleanUp();
    }

    /** Trả về số lượng key ước tính đang được theo dõi trong cache. */
    public long estimatedSize() {
        return requestLogs.estimatedSize();
    }

    /** Xóa sạch toàn bộ nhật ký (dùng cho việc reset giữa các bài test). */
    public void reset() {
        requestLogs.invalidateAll();
        requestLogs.cleanUp();
    }
}
