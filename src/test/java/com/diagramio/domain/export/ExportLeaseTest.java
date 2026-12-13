package com.diagramio.domain.export;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class ExportLeaseTest {
    private final Instant now = Instant.parse("2026-12-13T00:00:00Z");
    private final Duration duration = Duration.ofSeconds(10);
    private final InMemoryExportJobRepository repository = new InMemoryExportJobRepository(now);

    private ExportJob pending() {
        ExportJob job = ExportJob.pending(UUID.randomUUID(), UUID.randomUUID(), null,
                ExportFormat.JSON, UUID.randomUUID(), now);
        repository.insert(job);
        return job;
    }

    private Optional<ExportJob> claimAt(UUID id, UUID token, Instant at, Duration ttl, int max) {
        repository.setTime(at);
        return repository.claim(id, token, ttl, max);
    }

    private Optional<ExportJob> renewAt(UUID id, ExportLease owner, Instant at, Duration ttl) {
        repository.setTime(at);
        return repository.renew(id, owner, ttl);
    }

    private boolean completeAt(UUID id, ExportLease owner, ExportArtifact artifact, Instant at) {
        repository.setTime(at);
        return repository.complete(id, owner, artifact);
    }

    private boolean failAt(UUID id, ExportLease owner, ExportFailure failure, Instant at) {
        repository.setTime(at);
        return repository.fail(id, owner, failure);
    }

    private ExportJob claim(ExportJob job, Instant at, int max) {
        return claimAt(job.jobId(), UUID.randomUUID(), at, duration, max).orElseThrow();
    }

    private ExportArtifact artifact(String key) {
        return new ExportArtifact(key, "application/json", 2);
    }

    @Test
    void firstClaimStartsOneAttemptWithDeadline() {
        ExportJob initial = pending();
        ExportJob leased = claim(initial, now, 3);
        assertThat(initial.attemptCount()).isZero();
        assertThat(leased.attemptCount()).isEqualTo(1);
        assertThat(leased.startedAt()).isEqualTo(now);
        assertThat(leased.leaseExpiresAt()).isEqualTo(now.plus(duration));
    }

    @Test
    void activeLeaseCannotBeStolenBeforeExpiry() {
        ExportJob leased = claim(pending(), now, 3);
        assertThat(claimAt(leased.jobId(), UUID.randomUUID(), now.plusSeconds(9), duration, 3)).isEmpty();
    }

    @Test
    void crashRecoveryAtExactDeadlinePreservesSnapshotAndFirstStart() {
        ExportJob first = claim(pending(), now, 3);
        ExportJob second = claim(first, now.plusSeconds(10), 3);
        assertThat(second.status()).isEqualTo(ExportJobStatus.PROCESSING);
        assertThat(second.attemptCount()).isEqualTo(2);
        assertThat(second.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(second.snapshotRef()).isEqualTo(first.snapshotRef());
        assertThat(second.startedAt()).isEqualTo(first.startedAt());
    }

    @Test
    void expiredOwnerCannotCompleteFailOrRenewEvenBeforeReclaim() {
        ExportJob first = claim(pending(), now, 3);
        Instant expired = now.plusSeconds(10);
        assertThat(completeAt(first.jobId(), first.activeLease(), artifact("old"), expired)).isFalse();
        assertThat(failAt(first.jobId(), first.activeLease(), ExportFailure.INTERNAL_FAILURE, expired)).isFalse();
        assertThat(renewAt(first.jobId(), first.activeLease(), expired, duration)).isEmpty();
    }

    @Test
    void oldOwnerCannotPublishAfterNewWorkerClaims() {
        ExportJob first = claim(pending(), now, 3);
        ExportJob second = claim(first, now.plusSeconds(10), 3);
        assertThat(completeAt(first.jobId(), first.activeLease(), artifact("old"), now.plusSeconds(11))).isFalse();
        assertThat(failAt(first.jobId(), first.activeLease(), ExportFailure.RENDER_FAILED, now.plusSeconds(11))).isFalse();
        assertThat(renewAt(first.jobId(), first.activeLease(), now.plusSeconds(11), duration)).isEmpty();
        assertThat(completeAt(second.jobId(), second.activeLease(), artifact("new"), now.plusSeconds(11))).isTrue();
        assertThat(repository.findById(first.jobId()).orElseThrow().artifact().objectKey()).isEqualTo("new");
    }

    @Test
    void attemptFenceRejectsOldProofEvenIfTokenIsReused() {
        UUID token = UUID.randomUUID();
        ExportJob j = pending();
        ExportJob first = claimAt(j.jobId(), token, now, duration, 3).orElseThrow();
        ExportJob second = claimAt(j.jobId(), token, now.plusSeconds(10), duration, 3).orElseThrow();
        assertThat(completeAt(j.jobId(), first.activeLease(), artifact("old"), now.plusSeconds(11))).isFalse();
        assertThat(completeAt(j.jobId(), second.activeLease(), artifact("new"), now.plusSeconds(11))).isTrue();
    }

    @Test
    void heartbeatExtendsDeadlineWithoutIncrementingAttempts() {
        ExportJob first = claim(pending(), now, 3);
        ExportJob renewed = renewAt(first.jobId(), first.activeLease(), now.plusSeconds(8), duration).orElseThrow();
        assertThat(renewed.leaseExpiresAt()).isEqualTo(now.plusSeconds(18));
        assertThat(renewed.attemptCount()).isEqualTo(1);
        assertThat(claimAt(first.jobId(), UUID.randomUUID(), now.plusSeconds(10), duration, 3)).isEmpty();
        assertThat(completeAt(first.jobId(), first.activeLease(), artifact("ok"), now.plusSeconds(12))).isTrue();
    }

    @Test
    void heartbeatNeverShortensDeadlineAndRejectsBackwardsTime() {
        ExportJob first = claim(pending(), now, 3);
        ExportJob renewed = renewAt(first.jobId(), first.activeLease(), now.plusSeconds(1), Duration.ofSeconds(1)).orElseThrow();
        assertThat(renewed.leaseExpiresAt()).isEqualTo(first.leaseExpiresAt());
        assertThatThrownBy(() -> renewAt(first.jobId(), first.activeLease(), now, duration))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void exhaustedExpiredFinalAttemptFailsWithoutAnotherExecution() {
        ExportJob first = claim(pending(), now, 2);
        ExportJob second = claim(first, now.plusSeconds(10), 2);
        ExportJob exhausted = claim(second, now.plusSeconds(20), 2);
        assertThat(exhausted.status()).isEqualTo(ExportJobStatus.FAILED);
        assertThat(exhausted.failure()).isEqualTo(ExportFailure.ATTEMPTS_EXHAUSTED);
        assertThat(exhausted.attemptCount()).isEqualTo(2);
        assertThat(exhausted.leaseToken()).isNull();
        assertThat(claimAt(first.jobId(), UUID.randomUUID(), now.plusSeconds(21), duration, 2)).isEmpty();
    }

    @Test
    void finalAttemptMayFinishSuccessfullyBeforeExpiry() {
        ExportJob first = claim(pending(), now, 1);
        assertThat(completeAt(first.jobId(), first.activeLease(), artifact("ok"), now.plusSeconds(9))).isTrue();
        assertThat(repository.findById(first.jobId()).orElseThrow().status()).isEqualTo(ExportJobStatus.COMPLETED);
    }

    @Test
    void invalidLeasePoliciesAreRejected() {
        ExportJob p = pending();
        assertThatThrownBy(() -> p.claim(UUID.randomUUID(), now, Duration.ZERO, 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> p.claim(UUID.randomUUID(), now, Duration.ofSeconds(-1), 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> p.claim(UUID.randomUUID(), now, duration, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExportLease(UUID.randomUUID(), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void duplicateInsertCannotResetAttemptCountOrLease() {
        ExportJob p = pending();
        ExportJob first = claim(p, now, 3);
        assertThatThrownBy(() -> repository.insert(p)).isInstanceOf(IllegalStateException.class);
        assertThat(repository.findById(p.jobId()).orElseThrow()).isEqualTo(first);
        assertThatThrownBy(() -> repository.insert(first)).isInstanceOf(IllegalArgumentException.class);
    }

    private List<ExportJob> raceClaims(ExportJob j, Instant at) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<Optional<ExportJob>>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return claimAt(j.jobId(), UUID.randomUUID(), at, duration, 3);
                }));
            }
            start.countDown();
            List<ExportJob> winners = new ArrayList<>();
            for (var f : futures) {
                f.get(5, java.util.concurrent.TimeUnit.SECONDS).ifPresent(winners::add);
            }
            return winners;
        }
    }

    @Test
    void concurrentFirstClaimHasExactlyOneWinner() throws Exception {
        var winners = raceClaims(pending(), now);
        assertThat(winners).hasSize(1);
        assertThat(winners.getFirst().attemptCount()).isEqualTo(1);
    }

    @Test
    void concurrentReclaimHasExactlyOneWinner() throws Exception {
        var winners = raceClaims(claim(pending(), now, 3), now.plusSeconds(10));
        assertThat(winners).hasSize(1);
        assertThat(winners.getFirst().attemptCount()).isEqualTo(2);
    }

    @Test
    void missingJobsCannotBeMutated() {
        UUID missing = UUID.randomUUID();
        ExportLease owner = new ExportLease(UUID.randomUUID(), 1);
        assertThat(claimAt(missing, owner.token(), now, duration, 3)).isEmpty();
        assertThat(renewAt(missing, owner, now, duration)).isEmpty();
        assertThat(completeAt(missing, owner, artifact("ok"), now)).isFalse();
        assertThat(failAt(missing, owner, ExportFailure.INTERNAL_FAILURE, now)).isFalse();
    }

    @Test
    void terminalJobRejectsDuplicateResultAndHeartbeat() {
        ExportJob first = claim(pending(), now, 3);
        assertThat(completeAt(first.jobId(), first.activeLease(), artifact("first"), now)).isTrue();
        assertThat(completeAt(first.jobId(), first.activeLease(), artifact("second"), now)).isFalse();
        assertThat(renewAt(first.jobId(), first.activeLease(), now, duration)).isEmpty();
        assertThat(repository.findById(first.jobId()).orElseThrow().artifact().objectKey()).isEqualTo("first");
    }

    @Test
    void wrongTokenWithCorrectAttemptCannotCompleteOrRenew() {
        ExportJob job = claim(pending(), now, 3);
        ExportLease wrong = new ExportLease(UUID.randomUUID(), job.attemptCount());
        assertThat(completeAt(job.jobId(), wrong, artifact("bad"), now)).isFalse();
        assertThat(renewAt(job.jobId(), wrong, now, duration)).isEmpty();
    }

    @Test
    void lateUploadCannotOverwriteCurrentAttemptArtifact() {
        java.util.Map<String, ExportContent> objects = new java.util.HashMap<>();
        ExportStorage storage = (id, lease, content) -> {
            String key = "exports/" + id + "/" + lease.attempt() + "/result.json";
            objects.putIfAbsent(key, content);
            return new ExportArtifact(key, content.contentType(), content.bytes().length);
        };
        ExportJob first = claim(pending(), now, 3);
        ExportJob second = claim(first, now.plusSeconds(10), 3);
        ExportArtifact latest = storage.store(second.jobId(), second.activeLease(),
                new ExportContent(new byte[]{2}, "application/json"));
        assertThat(completeAt(second.jobId(), second.activeLease(), latest, now.plusSeconds(11))).isTrue();
        ExportArtifact late = storage.store(first.jobId(), first.activeLease(),
                new ExportContent(new byte[]{1}, "application/json"));
        assertThat(completeAt(first.jobId(), first.activeLease(), late, now.plusSeconds(12))).isFalse();
        assertThat(repository.findById(first.jobId()).orElseThrow().artifact()).isEqualTo(latest);
        assertThat(objects.get(latest.objectKey()).bytes()).containsExactly((byte) 2);
        assertThat(late.objectKey()).isNotEqualTo(latest.objectKey());
    }
}
