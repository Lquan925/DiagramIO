package com.diagramio.domain.export;

/** Atomically persists the job, immutable input snapshot and dispatch responsibility. */
public interface ExportSubmissionStore {
    void submit(ExportJob job, ExportSnapshot snapshot, int maxAttempts);
}
