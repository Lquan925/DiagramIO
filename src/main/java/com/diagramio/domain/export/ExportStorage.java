package com.diagramio.domain.export;

import java.util.UUID;

/** Proposal for Manh: immutable attempt-scoped objects, e.g. exports/{jobId}/{attempt}/result.
 * Retry of the SAME attempt must be idempotent; different attempts must not overwrite each
 * other's objects. Only the current lease may publish an artifact reference into the job DB.
 * An expired worker may still upload; fencing the DB alone cannot stop that external I/O.
 * Adapter failures need translation; classification and orphan cleanup remain to be agreed.
 */
public interface ExportStorage {
    ExportArtifact store(UUID jobId, ExportLease owner, ExportContent content);
}
