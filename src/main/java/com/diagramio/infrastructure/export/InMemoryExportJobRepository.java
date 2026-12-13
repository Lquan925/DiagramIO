package com.diagramio.infrastructure.export;

import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportFailure;
import com.diagramio.domain.export.ExportJob;
import com.diagramio.domain.export.ExportJobRepository;
import com.diagramio.domain.export.ExportJobStatus;
import com.diagramio.domain.export.ExportLease;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Lưu export job trong bộ nhớ tạm thời cho bước 2; đến bước 4 sẽ được thay thế bằng adapter PostgreSQL V9.
 * Tuân thủ đúng ngữ nghĩa lease fencing / bounded reclaim của {@link ExportJobRepository}.
 */
public class InMemoryExportJobRepository implements ExportJobRepository {

    private final Map<UUID, ExportJob> jobs = new HashMap<>();
    private final Clock clock;

    public InMemoryExportJobRepository() {
        this(Clock.systemUTC());
    }

    public InMemoryExportJobRepository(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public synchronized void insert(ExportJob pendingJob) {
        Objects.requireNonNull(pendingJob, "pendingJob");
        if (pendingJob.status() != ExportJobStatus.PENDING) {
            throw new IllegalArgumentException("PENDING only");
        }
        if (jobs.putIfAbsent(pendingJob.jobId(), pendingJob) != null) {
            throw new IllegalStateException("Export job already exists: " + pendingJob.jobId());
        }
    }

    @Override
    public synchronized Optional<ExportJob> findById(UUID jobId) {
        if (jobId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(jobs.get(jobId));
    }

    @Override
    public synchronized Optional<ExportJob> claim(UUID jobId, UUID token, Duration leaseDuration, int maxAttempts) {
        if (jobId == null) {
            return Optional.empty();
        }
        ExportJob current = jobs.get(jobId);
        Instant now = clock.instant();
        if (current == null || !current.canClaimAt(now)) {
            return Optional.empty();
        }
        ExportJob next = current.claim(token, now, leaseDuration, maxAttempts);
        jobs.put(jobId, next);
        return Optional.of(next);
    }

    @Override
    public synchronized Optional<ExportJob> renew(UUID jobId, ExportLease owner, Duration leaseDuration) {
        if (jobId == null) {
            return Optional.empty();
        }
        ExportJob current = jobs.get(jobId);
        if (current == null) {
            return Optional.empty();
        }
        try {
            ExportJob next = current.renew(owner, clock.instant(), leaseDuration);
            jobs.put(jobId, next);
            return Optional.of(next);
        } catch (IllegalStateException lost) {
            return Optional.empty();
        }
    }

    @Override
    public synchronized boolean complete(UUID jobId, ExportLease owner, ExportArtifact artifact) {
        if (jobId == null) {
            return false;
        }
        ExportJob current = jobs.get(jobId);
        if (current == null) {
            return false;
        }
        try {
            jobs.put(jobId, current.complete(owner, artifact, clock.instant()));
            return true;
        } catch (IllegalStateException lost) {
            return false;
        }
    }

    @Override
    public synchronized boolean fail(UUID jobId, ExportLease owner, ExportFailure failure) {
        if (jobId == null) {
            return false;
        }
        ExportJob current = jobs.get(jobId);
        if (current == null) {
            return false;
        }
        try {
            jobs.put(jobId, current.fail(owner, failure, clock.instant()));
            return true;
        } catch (IllegalStateException lost) {
            return false;
        }
    }
}
