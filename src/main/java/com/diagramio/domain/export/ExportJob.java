package com.diagramio.domain.export;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Immutable lifecycle with lease fencing and bounded reclaim. Repository mutations enforce ownership atomically. */
public record ExportJob(UUID jobId, UUID diagramId, UUID requestedBy, ExportFormat format,
                        UUID snapshotRef, ExportJobStatus status, Instant createdAt,
                        Instant startedAt, Instant finishedAt, ExportArtifact artifact,
                        ExportFailure failure, int attemptCount, UUID leaseToken,
                        Instant leaseUpdatedAt, Instant leaseExpiresAt) {
    public ExportJob {
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(diagramId, "diagramId");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(snapshotRef, "snapshotRef");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        boolean noLease = leaseToken == null && leaseUpdatedAt == null && leaseExpiresAt == null;
        boolean valid = switch (status) {
            case PENDING -> attemptCount == 0 && startedAt == null && finishedAt == null
                    && artifact == null && failure == null && noLease;
            case PROCESSING -> attemptCount > 0 && startedAt != null && finishedAt == null
                    && artifact == null && failure == null && leaseToken != null
                    && leaseUpdatedAt != null && leaseExpiresAt != null;
            case COMPLETED -> attemptCount > 0 && startedAt != null && finishedAt != null
                    && artifact != null && failure == null && noLease;
            case FAILED -> attemptCount > 0 && startedAt != null && finishedAt != null
                    && artifact == null && failure != null && noLease;
        };
        if (!valid) {
            throw new IllegalArgumentException("inconsistent export job state");
        }
        if ((startedAt != null && startedAt.isBefore(createdAt))
                || (finishedAt != null && finishedAt.isBefore(startedAt))
                || (leaseUpdatedAt != null && leaseUpdatedAt.isBefore(startedAt))
                || (leaseExpiresAt != null && !leaseExpiresAt.isAfter(leaseUpdatedAt))) {
            throw new IllegalArgumentException("job timestamps must be ordered");
        }
    }

    public static ExportJob pending(UUID jobId, UUID diagramId, UUID requestedBy,
                                    ExportFormat format, UUID snapshotRef, Instant now) {
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef,
                ExportJobStatus.PENDING, now, null, null, null, null, 0, null, null, null);
    }

    public boolean canClaimAt(Instant now) {
        Objects.requireNonNull(now, "now");
        return !now.isBefore(createdAt) && (status == ExportJobStatus.PENDING
                || (status == ExportJobStatus.PROCESSING && !now.isBefore(leaseExpiresAt)));
    }

    /** First claim or reclaim at/after expiry. The expired final attempt becomes FAILED. */
    public ExportJob claim(UUID token, Instant now, Duration leaseDuration, int maxAttempts) {
        Objects.requireNonNull(token, "token");
        requirePositive(leaseDuration);
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        if (!canClaimAt(now)) {
            throw new IllegalStateException("job is not claimable");
        }
        if (attemptCount >= maxAttempts) {
            return terminal(ExportJobStatus.FAILED, null, ExportFailure.ATTEMPTS_EXHAUSTED, now);
        }
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef,
                ExportJobStatus.PROCESSING, createdAt, startedAt == null ? now : startedAt,
                null, null, null, Math.incrementExact(attemptCount), token, now, now.plus(leaseDuration));
    }

    public ExportLease activeLease() {
        if (status != ExportJobStatus.PROCESSING) {
            throw new IllegalStateException("no active lease");
        }
        return new ExportLease(leaseToken, attemptCount);
    }

    /** Expired ownership cannot be resurrected; a heartbeat never shortens the deadline. */
    public ExportJob renew(ExportLease owner, Instant now, Duration leaseDuration) {
        requireOwner(owner, now);
        requirePositive(leaseDuration);
        Instant proposed = now.plus(leaseDuration);
        Instant expiry = proposed.isAfter(leaseExpiresAt) ? proposed : leaseExpiresAt;
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef, status,
                createdAt, startedAt, null, null, null, attemptCount, leaseToken, now, expiry);
    }

    public ExportJob complete(ExportLease owner, ExportArtifact result, Instant now) {
        requireOwner(owner, now);
        return terminal(ExportJobStatus.COMPLETED, Objects.requireNonNull(result), null, now);
    }

    public ExportJob fail(ExportLease owner, ExportFailure reason, Instant now) {
        requireOwner(owner, now);
        return terminal(ExportJobStatus.FAILED, null, Objects.requireNonNull(reason), now);
    }

    private ExportJob terminal(ExportJobStatus target, ExportArtifact result,
                               ExportFailure reason, Instant now) {
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef, target,
                createdAt, startedAt, now, result, reason, attemptCount, null, null, null);
    }

    private void requireOwner(ExportLease owner, Instant now) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(now, "now");
        if (status != ExportJobStatus.PROCESSING || !activeLease().equals(owner)
                || !now.isBefore(leaseExpiresAt)) {
            throw new IllegalStateException("lease is no longer owned");
        }
        if (now.isBefore(leaseUpdatedAt)) {
            throw new IllegalArgumentException("time moved backwards");
        }
    }

    private static void requirePositive(Duration duration) {
        Objects.requireNonNull(duration, "leaseDuration");
        if (duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException("leaseDuration must be positive");
        }
    }
}
