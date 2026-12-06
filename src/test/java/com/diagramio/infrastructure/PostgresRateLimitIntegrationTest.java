package com.diagramio.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.domain.security.RateLimitDecision;
import com.diagramio.domain.security.RateLimitStore;
import com.diagramio.infrastructure.security.PostgresRateLimitStore;
import com.diagramio.infrastructure.security.RateLimitCleanupTask;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Kiểm thử rate limiter dùng chung qua PostgreSQL cho kịch bản nhiều instance,
 * cạnh tranh đồng thời, dọn dẹp theo lô và luồng HTTP 429 qua MockMvc.
 */
@SpringBootTest(properties = {
        "rate-limit.auth.store=postgres",
        "rate-limit.auth.max-requests=3",
        "rate-limit.auth.window-seconds=60"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class PostgresRateLimitIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RateLimitStore appRateLimitStore;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void clearRateLimitTable() {
        jdbcTemplate.execute("DELETE FROM auth_rate_limits");
    }

    @Test
    void createsPostgresStoreBeanAndEnforcesSharedQuotaAcrossTwoInstances() {
        assertThat(appRateLimitStore).isInstanceOf(PostgresRateLimitStore.class);

        MutableClock sharedClock = new MutableClock(Instant.parse("2026-12-05T00:00:00Z"));
        PostgresRateLimitStore instance1 = new PostgresRateLimitStore(jdbcTemplate, 3, Duration.ofSeconds(60), sharedClock);
        PostgresRateLimitStore instance2 = new PostgresRateLimitStore(jdbcTemplate, 3, Duration.ofSeconds(60), sharedClock);

        String key = "203.0.113.10:/api/v1/auth/login";
        assertThat(instance1.tryAcquire(key).allowed()).isTrue();
        assertThat(instance2.tryAcquire(key).allowed()).isTrue();

        sharedClock.advance(Duration.ofSeconds(10));
        assertThat(instance1.tryAcquire(key).allowed()).isTrue();

        RateLimitDecision deniedFromInstance2 = instance2.tryAcquire(key);
        assertThat(deniedFromInstance2.allowed()).isFalse();
        assertThat(deniedFromInstance2.retryAfterSeconds()).isEqualTo(50L);

        RateLimitDecision deniedFromInstance1 = instance1.tryAcquire(key);
        assertThat(deniedFromInstance1.allowed()).isFalse();
        assertThat(deniedFromInstance1.retryAfterSeconds()).isEqualTo(50L);

        sharedClock.advance(Duration.ofSeconds(51));
        assertThat(instance2.tryAcquire(key).allowed()).isTrue();
    }

    @Test
    void concurrentRequestsSplitAcrossTwoInstancesHonorExactQuota() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneId.of("UTC"));
        PostgresRateLimitStore instance1 = new PostgresRateLimitStore(jdbcTemplate, 5, Duration.ofSeconds(60), clock);
        PostgresRateLimitStore instance2 = new PostgresRateLimitStore(jdbcTemplate, 5, Duration.ofSeconds(60), clock);
        String key = "198.51.100.77:/api/v1/auth/register";

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                PostgresRateLimitStore target = (i % 2 == 0) ? instance1 : instance2;
                futures.add(pool.submit(() -> {
                    start.await();
                    if (target.tryAcquire(key).allowed()) {
                        allowed.incrementAndGet();
                    } else {
                        denied.incrementAndGet();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(allowed.get()).isEqualTo(5);
        assertThat(denied.get()).isEqualTo(11);
        Integer storedCount = jdbcTemplate.queryForObject(
                "SELECT request_count FROM auth_rate_limits WHERE rate_key = ?",
                Integer.class,
                key);
        assertThat(storedCount).isEqualTo(6);
    }

    @Test
    void cleanupRemovesExpiredRowsInBatchesAndKeepsActiveOnes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T00:00:00Z"));
        PostgresRateLimitStore store = new PostgresRateLimitStore(jdbcTemplate, 5, Duration.ofSeconds(60), clock);

        store.tryAcquire("expired-1");
        store.tryAcquire("expired-2");
        store.tryAcquire("expired-3");

        clock.advance(Duration.ofSeconds(30));
        store.tryAcquire("active-1");

        clock.advance(Duration.ofSeconds(35));
        RateLimitCleanupTask cleanupTask = new RateLimitCleanupTask(store, 2, 10, clock);
        int deleted = cleanupTask.cleanUpExpiredEntries();

        assertThat(deleted).isEqualTo(3);
        List<String> remainingKeys = jdbcTemplate.queryForList(
                "SELECT rate_key FROM auth_rate_limits ORDER BY rate_key", String.class);
        assertThat(remainingKeys).containsExactly("active-1");
    }

    @Test
    void hashesLongKeyInsideVarchar255Column() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneId.of("UTC"));
        PostgresRateLimitStore store = new PostgresRateLimitStore(jdbcTemplate, 1, Duration.ofSeconds(60), clock);
        String longKey = "ip-" + "x".repeat(300) + ":/api/v1/auth/login";

        assertThat(store.tryAcquire(longKey).allowed()).isTrue();
        assertThat(store.tryAcquire(longKey).allowed()).isFalse();

        Integer count = jdbcTemplate.queryForObject("SELECT count(*) FROM auth_rate_limits", Integer.class);
        assertThat(count).isEqualTo(1);
    }

    @Test
    void httpFilterSharesPostgresQuotaWithPeerInstanceAndReturns429() throws Exception {
        String forwardedIp = "203.0.113.99";
        String loginBody = "{\"email\":\"uet@gmail.com\",\"password\":\"uet123456\"}";
        PostgresRateLimitStore peerInstance = new PostgresRateLimitStore(
                jdbcTemplate, 3, Duration.ofSeconds(60), Clock.systemUTC());

        // Peer instance tiêu thụ trước 2 lượt cho cùng IP và endpoint
        assertThat(peerInstance.tryAcquire(forwardedIp + ":/api/v1/auth/login").allowed()).isTrue();
        assertThat(peerInstance.tryAcquire(forwardedIp + ":/api/v1/auth/login").allowed()).isTrue();

        // Request thứ 3 qua HTTP vẫn thành công
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("X-Forwarded-For", forwardedIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody))
                .andExpect(status().isOk());

        // Request thứ 4 vượt hạn mức dùng chung bị chặn 429 với header Retry-After và body ErrorResponse
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("X-Forwarded-For", forwardedIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.error").value("Too Many Requests"))
                .andExpect(jsonPath("$.message").value("Too many requests. Please try again later."))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"));
    }

    private static class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration duration) {
            this.current = this.current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
