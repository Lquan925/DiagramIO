package com.diagramio.infrastructure.export;

import com.diagramio.domain.export.ExportJob;
import com.diagramio.domain.export.ExportJobRepository;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lưu export job trong bộ nhớ khi chưa gắn repository bền vững từ nhánh Trang/Quân.
 * Bảo đảm ràng buộc không ghi đè insert và compare-and-set nguyên tử trên {@code replace}.
 */
public class InMemoryExportJobRepository implements ExportJobRepository {

    private final ConcurrentHashMap<UUID, ExportJob> jobs = new ConcurrentHashMap<>();

    @Override
    public void insert(ExportJob pendingJob) {
        Objects.requireNonNull(pendingJob, "pendingJob");
        if (jobs.putIfAbsent(pendingJob.jobId(), pendingJob) != null) {
            throw new IllegalStateException("Export job already exists: " + pendingJob.jobId());
        }
    }

    @Override
    public Optional<ExportJob> findById(UUID jobId) {
        if (jobId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(jobs.get(jobId));
    }

    @Override
    public boolean replace(ExportJob expected, ExportJob replacement) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(replacement, "replacement");
        if (!expected.jobId().equals(replacement.jobId())) {
            return false;
        }
        return jobs.replace(expected.jobId(), expected, replacement);
    }
}
