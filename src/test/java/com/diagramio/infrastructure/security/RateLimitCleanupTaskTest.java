package com.diagramio.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.security.RateLimitStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RateLimitCleanupTaskTest {

    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");
    private static final int BATCH_SIZE = 100;
    private static final int MAX_BATCHES = 5;

    private RateLimitStore store;
    private RateLimitCleanupTask cleanupTask;

    @BeforeEach
    void setUp() {
        store = mock(RateLimitStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        cleanupTask = new RateLimitCleanupTask(store, BATCH_SIZE, MAX_BATCHES, clock);
    }

    @Test
    void stopsAfterPartialBatch() {
        when(store.deleteExpiredBefore(NOW, BATCH_SIZE)).thenReturn(37);

        int deleted = cleanupTask.cleanUpExpiredEntries(NOW);

        assertThat(deleted).isEqualTo(37);
        verify(store, times(1)).deleteExpiredBefore(NOW, BATCH_SIZE);
    }

    @Test
    void loopsAcrossFullBatchesUntilPartialBatch() {
        when(store.deleteExpiredBefore(NOW, BATCH_SIZE))
                .thenReturn(100)
                .thenReturn(100)
                .thenReturn(19);

        int deleted = cleanupTask.cleanUpExpiredEntries(NOW);

        assertThat(deleted).isEqualTo(219);
        verify(store, times(3)).deleteExpiredBefore(NOW, BATCH_SIZE);
    }

    @Test
    void capsExecutionAtMaxBatchesPerRun() {
        when(store.deleteExpiredBefore(NOW, BATCH_SIZE)).thenReturn(100);

        int deleted = cleanupTask.cleanUpExpiredEntries(NOW);

        assertThat(deleted).isEqualTo(500);
        verify(store, times(MAX_BATCHES)).deleteExpiredBefore(NOW, BATCH_SIZE);
    }

    @Test
    void scheduledInvocationUsesInjectedClock() {
        when(store.deleteExpiredBefore(any(), eq(BATCH_SIZE))).thenReturn(0);

        int deleted = cleanupTask.cleanUpExpiredEntries();

        assertThat(deleted).isZero();
        verify(store).deleteExpiredBefore(NOW, BATCH_SIZE);
    }
}
