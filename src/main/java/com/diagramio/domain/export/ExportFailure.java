package com.diagramio.domain.export;

/** Safe codes only. Never persist SDK messages, credentials or stack traces here. */
public enum ExportFailure {
    RENDER_FAILED, STORAGE_FAILED, SNAPSHOT_UNAVAILABLE, INTERNAL_FAILURE, ATTEMPTS_EXHAUSTED
}
