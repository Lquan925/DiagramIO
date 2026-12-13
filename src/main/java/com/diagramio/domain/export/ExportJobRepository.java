package com.diagramio.domain.export;

import java.util.Optional;
import java.util.UUID;

/** Draft repository, no database implementation. Does not itself authorize reads. */
public interface ExportJobRepository {
    /** Insert only; duplicate job IDs must not overwrite an existing job. */
    void insert(ExportJob pendingJob);

    Optional<ExportJob> findById(UUID jobId);

    /** Atomic optimistic compare-and-set; false when expected state no longer matches.
     * Future leases/fencing and outbox transaction contracts remain to be agreed.
     */
    boolean replace(ExportJob expected, ExportJob replacement);
}
