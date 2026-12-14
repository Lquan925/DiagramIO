package com.diagramio.domain.export;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Test-only reference semantics. A synchronized map is NOT a distributed production adapter. */
final class InMemoryExportJobRepository implements ExportJobRepository {
    private final Map<UUID, ExportJob> jobs = new HashMap<>();
    private Instant now;

    InMemoryExportJobRepository(Instant initialTime) {
        now = initialTime;
    }

    synchronized void setTime(Instant time) {
        now = time;
    }

    @Override
    public synchronized void insert(ExportJob job) {
        if (job.status() != ExportJobStatus.PENDING) {
            throw new IllegalArgumentException("PENDING only");
        }
        if (jobs.putIfAbsent(job.jobId(), job) != null) {
            throw new IllegalStateException("duplicate job");
        }
    }

    @Override
    public synchronized Optional<ExportJob> findById(UUID id) {
        return Optional.ofNullable(jobs.get(id));
    }

    @Override
    public synchronized Optional<ExportJob> claim(UUID id, UUID token, Duration duration, int maxAttempts) {
        ExportJob current = jobs.get(id);
        if (current == null || !current.canClaimAt(now)) {
            return Optional.empty();
        }
        ExportJob next = current.claim(token, now, duration, maxAttempts);
        jobs.put(id, next);
        return Optional.of(next);
    }

    @Override
    public synchronized Optional<ExportJob> renew(UUID id, ExportLease owner, Duration duration) {
        ExportJob current = jobs.get(id);
        if (current == null) {
            return Optional.empty();
        }
        try {
            ExportJob next = current.renew(owner, now, duration);
            jobs.put(id, next);
            return Optional.of(next);
        } catch (IllegalStateException lost) {
            return Optional.empty();
        }
    }

    @Override
    public synchronized boolean complete(UUID id, ExportLease owner, ExportArtifact artifact) {
        ExportJob current = jobs.get(id);
        if (current == null) {
            return false;
        }
        try {
            jobs.put(id, current.complete(owner, artifact, now));
            return true;
        } catch (IllegalStateException lost) {
            return false;
        }
    }

    @Override
    public synchronized boolean fail(UUID id, ExportLease owner, ExportFailure failure) {
        ExportJob current = jobs.get(id);
        if (current == null) {
            return false;
        }
        try {
            jobs.put(id, current.fail(owner, failure, now));
            return true;
        } catch (IllegalStateException lost) {
            return false;
        }
    }
}
