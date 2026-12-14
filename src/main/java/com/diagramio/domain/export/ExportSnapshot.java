package com.diagramio.domain.export;

import com.diagramio.domain.diagram.DiagramData;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Snapshot bất biến làm đầu vào cho bộ render xuất sơ đồ. */
public record ExportSnapshot(UUID snapshotId, UUID diagramId, int diagramVersion,
                             String title, DiagramData data, Instant capturedAt) {
    /** One immutable input per diagram revision; format and requesting user do not change content. */
    public static UUID referenceFor(UUID diagramId, int version) {
        return UUID.nameUUIDFromBytes(("diagramio:export-snapshot:v1:"+diagramId+":"+version)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    public ExportSnapshot {
        Objects.requireNonNull(snapshotId, "snapshotId");
        Objects.requireNonNull(diagramId, "diagramId");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(capturedAt, "capturedAt");
        if (diagramVersion < 0) {
            throw new IllegalArgumentException("diagramVersion must be nonnegative");
        }
    }
}
