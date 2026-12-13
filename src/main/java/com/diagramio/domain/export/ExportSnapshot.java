package com.diagramio.domain.export;

import com.diagramio.domain.diagram.DiagramData;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Proposed immutable input; snapshotId is the queue snapshotRef. Persistence is not implemented. */
public record ExportSnapshot(UUID snapshotId, UUID diagramId, int diagramVersion,
                             String title, DiagramData data, Instant capturedAt) {
    public ExportSnapshot {
        Objects.requireNonNull(snapshotId, "snapshotId");
        Objects.requireNonNull(diagramId, "diagramId");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(capturedAt, "capturedAt");
        if (diagramVersion < 0) throw new IllegalArgumentException("diagramVersion must be nonnegative");
    }
}
