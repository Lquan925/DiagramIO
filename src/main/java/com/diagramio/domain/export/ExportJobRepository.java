package com.diagramio.domain.export;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Port lưu trạng thái export job; mỗi mutation là nguyên tử theo trạng thái mới nhất,
 * kiểm tra thời hạn lease và attempt fence.
 */
public interface ExportJobRepository {

    /** Insert PENDING only; duplicate IDs must not overwrite existing jobs. */
    void insert(ExportJob pendingJob);

    /** Does not itself authorize reads. */
    Optional<ExportJob> findById(UUID jobId);

    /**
     * Empty if missing, terminal or lease still active. Otherwise returns newly leased job,
     * or FAILED/ATTEMPTS_EXHAUSTED if the expired job has consumed maxAttempts.
     */
    Optional<ExportJob> claim(UUID jobId, UUID token, Duration leaseDuration, int maxAttempts);

    /** Empty if missing, wrong attempt/token, expired or terminal. Never revive an expired lease. */
    Optional<ExportJob> renew(UUID jobId, ExportLease owner, Duration leaseDuration);

    /** False if ownership has expired/changed or job is terminal/missing. */
    boolean complete(UUID jobId, ExportLease owner, ExportArtifact artifact);

    /** False if ownership has expired/changed or job is terminal/missing. */
    boolean fail(UUID jobId, ExportLease owner, ExportFailure failure);
}
