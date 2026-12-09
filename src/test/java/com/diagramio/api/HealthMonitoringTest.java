package com.diagramio.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.DatabaseHealth;
import com.diagramio.domain.DependencyHealthCheck;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

class HealthMonitoringTest {

    @Test
    void cachesHealthSnapshotWithinTtlAndRefreshesAfterExpiry() {
        DatabaseHealth db = mock(DatabaseHealth.class);
        when(db.isUp()).thenReturn(true, false);

        MutableClock clock = new MutableClock(Instant.parse("2026-12-08T00:00:00Z"));
        HealthController controller = new HealthController(db, List.of(), clock, Duration.ofSeconds(2), Duration.ofSeconds(1));
        try {
            assertThat(controller.health().getStatusCode()).isEqualTo(HttpStatus.OK);
            clock.advance(Duration.ofMillis(1500));
            assertThat(controller.health().getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(db, times(1)).isUp();

            clock.advance(Duration.ofMillis(600));
            assertThat(controller.health().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            verify(db, times(2)).isUp();
        } finally {
            controller.shutdown();
        }
    }

    @Test
    void marksSlowDependencyDownWhenCheckExceedsTimeout() {
        DatabaseHealth slowDb = () -> {
            try {
                Thread.sleep(2_000);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        };

        HealthController controller = new HealthController(
                slowDb, List.of(), Clock.systemUTC(), Duration.ZERO, Duration.ofMillis(100));
        try {
            long start = System.nanoTime();
            ResponseEntity<Map<String, String>> response = controller.health();
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getBody()).containsEntry("status", "DOWN").containsEntry("database", "DOWN");
            assertThat(elapsedMs).isLessThan(1_000);
        } finally {
            controller.shutdown();
        }
    }

    @Test
    void aggregatesCriticalAndNonCriticalDependencies() {
        DatabaseHealth db = () -> true;
        DependencyHealthCheck replica = new DependencyHealthCheck() {
            @Override
            public String name() {
                return "readReplica";
            }

            @Override
            public boolean isUp() {
                return false;
            }

            @Override
            public boolean critical() {
                return false;
            }
        };
        DependencyHealthCheck minio = new DependencyHealthCheck() {
            @Override
            public String name() {
                return "minio";
            }

            @Override
            public boolean isUp() {
                return true;
            }
        };

        HealthController controller = new HealthController(
                db, List.of(replica, minio), Clock.systemUTC(), Duration.ZERO, Duration.ofSeconds(1));
        try {
            ResponseEntity<Map<String, String>> response = controller.health();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody())
                    .containsEntry("status", "UP")
                    .containsEntry("database", "UP")
                    .containsEntry("readReplica", "DOWN")
                    .containsEntry("minio", "UP");
        } finally {
            controller.shutdown();
        }
    }

    @Test
    void runsSlowChecksInParallelWithinSingleTimeoutBudgetAndIgnoresReservedNames() {
        DatabaseHealth slowDb = () -> {
            sleepMillis(2_000);
            return true;
        };
        DependencyHealthCheck slowReplica = namedCheck("readReplica", () -> {
            sleepMillis(2_000);
            return true;
        });
        DependencyHealthCheck slowMinio = namedCheck("minio", () -> {
            sleepMillis(2_000);
            return true;
        });
        DependencyHealthCheck reservedOverride = namedCheck("database", () -> true);
        DependencyHealthCheck healthyRedis = namedCheck("redis", () -> true);

        HealthController controller = new HealthController(
                slowDb,
                List.of(slowReplica, slowMinio, reservedOverride, healthyRedis),
                Clock.systemUTC(),
                Duration.ZERO,
                Duration.ofMillis(150));
        try {
            long start = System.nanoTime();
            ResponseEntity<Map<String, String>> response = controller.health();
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getBody())
                    .containsEntry("status", "DOWN")
                    .containsEntry("database", "DOWN")
                    .containsEntry("readReplica", "DOWN")
                    .containsEntry("minio", "DOWN")
                    .containsEntry("redis", "UP");
            assertThat(elapsedMs).isLessThan(700);
        } finally {
            controller.shutdown();
        }
    }

    private static DependencyHealthCheck namedCheck(String name, java.util.function.BooleanSupplier check) {
        return new DependencyHealthCheck() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public boolean isUp() {
                return check.getAsBoolean();
            }
        };
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
