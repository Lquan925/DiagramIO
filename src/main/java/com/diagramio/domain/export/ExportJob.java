package com.diagramio.domain.export;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Proposed immutable lifecycle. Authorization and distributed ownership belong to future services/adapters. */
public record ExportJob(UUID jobId, UUID diagramId, UUID requestedBy, ExportFormat format,
                        UUID snapshotRef, ExportJobStatus status, Instant createdAt,
                        Instant startedAt, Instant finishedAt, ExportArtifact artifact,
                        ExportFailure failure) {
    public ExportJob {
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(diagramId, "diagramId");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(snapshotRef, "snapshotRef");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        // requestedBy may be null in the proposal; it never grants access to a job.
        boolean valid = switch (status) {
            case PENDING -> startedAt == null && finishedAt == null && artifact == null && failure == null;
            case PROCESSING -> startedAt != null && finishedAt == null && artifact == null && failure == null;
            case COMPLETED -> startedAt != null && finishedAt != null && artifact != null && failure == null;
            case FAILED -> startedAt != null && finishedAt != null && artifact == null && failure != null;
        };
        if (!valid) throw new IllegalArgumentException("inconsistent export job state");
        if (startedAt != null && startedAt.isBefore(createdAt)
                || finishedAt != null && finishedAt.isBefore(startedAt)) {
            throw new IllegalArgumentException("job timestamps must be ordered");
        }
    }

    public static ExportJob pending(UUID jobId, UUID diagramId, UUID requestedBy,
                                    ExportFormat format, UUID snapshotRef, Instant now) {
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef,
                ExportJobStatus.PENDING, now, null, null, null, null);
    }

    public ExportJob start(Instant now) {
        requireStatus(ExportJobStatus.PENDING);
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef,
                ExportJobStatus.PROCESSING, createdAt, Objects.requireNonNull(now), null, null, null);
    }

    public ExportJob complete(ExportArtifact result, Instant now) {
        requireStatus(ExportJobStatus.PROCESSING);
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef,
                ExportJobStatus.COMPLETED, createdAt, startedAt, Objects.requireNonNull(now),
                Objects.requireNonNull(result), null);
    }

    public ExportJob fail(ExportFailure reason, Instant now) {
        requireStatus(ExportJobStatus.PROCESSING);
        return new ExportJob(jobId, diagramId, requestedBy, format, snapshotRef,
                ExportJobStatus.FAILED, createdAt, startedAt, Objects.requireNonNull(now), null,
                Objects.requireNonNull(reason));
    }

    private void requireStatus(ExportJobStatus expected) {
        if (status != expected) throw new IllegalStateException("invalid export transition from " + status);
    }
}
