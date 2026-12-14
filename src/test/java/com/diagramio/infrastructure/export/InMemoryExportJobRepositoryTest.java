package com.diagramio.infrastructure.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportFailure;
import com.diagramio.domain.export.ExportFormat;
import com.diagramio.domain.export.ExportJob;
import com.diagramio.domain.export.ExportJobStatus;
import com.diagramio.domain.export.ExportLease;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class InMemoryExportJobRepositoryTest {

    @Test
    void supportsInsertClaimRenewReclaimExhaustAndTerminalTransitions() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-13T10:00:00Z"));
        InMemoryExportJobRepository repo = new InMemoryExportJobRepository(clock);
        UUID jobId = UUID.randomUUID();
        ExportJob pending = ExportJob.pending(jobId, UUID.randomUUID(), UUID.randomUUID(),
                ExportFormat.JSON, UUID.randomUUID(), clock.instant());

        repo.insert(pending);
        assertThat(repo.findById(jobId)).contains(pending);
        assertThatThrownBy(() -> repo.insert(pending)).isInstanceOf(IllegalStateException.class);

        ExportJob attempt1 = repo.claim(jobId, UUID.randomUUID(), Duration.ofSeconds(10), 2).orElseThrow();
        assertThat(attempt1.attemptCount()).isEqualTo(1);
        assertThat(repo.claim(jobId, UUID.randomUUID(), Duration.ofSeconds(10), 2)).isEmpty();

        // Renew extends lease without changing attempt count.
        clock.advance(Duration.ofSeconds(8));
        ExportJob renewed = repo.renew(jobId, attempt1.activeLease(), Duration.ofSeconds(10)).orElseThrow();
        assertThat(renewed.leaseExpiresAt()).isEqualTo(Instant.parse("2026-12-13T10:00:18Z"));
        assertThat(renewed.attemptCount()).isEqualTo(1);

        // Expire -> reclaim on attempt 2 -> old lease rejected.
        clock.set(Instant.parse("2026-12-13T10:00:18Z"));
        ExportJob attempt2 = repo.claim(jobId, UUID.randomUUID(), Duration.ofSeconds(10), 2).orElseThrow();
        assertThat(attempt2.attemptCount()).isEqualTo(2);
        assertThat(repo.complete(jobId, attempt1.activeLease(),
                new ExportArtifact("exports/" + jobId + "/1/result.json", "application/json", 10L))).isFalse();

        ExportArtifact valid = new ExportArtifact("exports/" + jobId + "/2/result.json", "application/json", 12L);
        assertThat(repo.complete(jobId, attempt2.activeLease(), valid)).isTrue();
        assertThat(repo.findById(jobId)).get().extracting(ExportJob::status).isEqualTo(ExportJobStatus.COMPLETED);
        assertThat(repo.claim(jobId, UUID.randomUUID(), Duration.ofSeconds(10), 2)).isEmpty();
    }

    @Test
    void marksExhaustedOnExpiryAndRejectsNonPendingInsert() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-13T10:00:00Z"));
        InMemoryExportJobRepository repo = new InMemoryExportJobRepository(clock);
        UUID jobId = UUID.randomUUID();
        ExportJob pending = ExportJob.pending(jobId, UUID.randomUUID(), null,
                ExportFormat.PNG, UUID.randomUUID(), clock.instant());
        repo.insert(pending);

        ExportJob attempt1 = repo.claim(jobId, UUID.randomUUID(), Duration.ofSeconds(5), 1).orElseThrow();
        assertThatThrownBy(() -> repo.insert(attempt1)).isInstanceOf(IllegalArgumentException.class);

        clock.advance(Duration.ofSeconds(5));
        ExportJob exhausted = repo.claim(jobId, UUID.randomUUID(), Duration.ofSeconds(5), 1).orElseThrow();
        assertThat(exhausted.status()).isEqualTo(ExportJobStatus.FAILED);
        assertThat(exhausted.failure()).isEqualTo(ExportFailure.ATTEMPTS_EXHAUSTED);
        assertThat(repo.fail(jobId, new ExportLease(UUID.randomUUID(), 1), ExportFailure.INTERNAL_FAILURE)).isFalse();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant initial) {
            this.now = initial;
        }

        void advance(Duration d) {
            this.now = now.plus(d);
        }

        void set(Instant next) {
            this.now = next;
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
            return now;
        }
    }
}
