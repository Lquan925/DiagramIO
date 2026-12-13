package com.diagramio.domain.export;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** Proposed Primary-only repository. No production implementation exists yet.
 * Each mutation is atomic against the latest persisted state, including expiry and attempt fence.
 * Production adapters obtain authoritative DB time once inside the atomic operation.
 * Callers cannot supply a timestamp to bypass expiry checks; tests inject a repository clock.
 */
public interface ExportJobRepository {
    /** Insert PENDING only; duplicate IDs must not overwrite existing jobs. */
    void insert(ExportJob pendingJob);

    /** Does not itself authorize reads. */
    Optional<ExportJob> findById(UUID jobId);

    /** Empty: missing, terminal or lease still active. Otherwise returns newly leased job,
     * or FAILED/ATTEMPTS_EXHAUSTED if the expired job has consumed maxAttempts.
     * Check the returned status before executing work. Token is fresh for every claim;
     * increment the attempt atomically. Never implement this as an unlocked read then write.
     */
    Optional<ExportJob> claim(UUID jobId, UUID token, Duration leaseDuration, int maxAttempts);

    /** Empty if missing, wrong attempt/token, expired or terminal. Never revive an expired lease. */
    Optional<ExportJob> renew(UUID jobId, ExportLease owner, Duration leaseDuration);

    /** False if ownership has expired/changed or job is terminal/missing. */
    boolean complete(UUID jobId, ExportLease owner, ExportArtifact artifact);

    /** False if ownership has expired/changed or job is terminal/missing. */
    boolean fail(UUID jobId, ExportLease owner, ExportFailure failure);
}
