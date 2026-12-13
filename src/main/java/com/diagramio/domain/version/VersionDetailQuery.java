package com.diagramio.domain.version;

import com.diagramio.domain.access.Caller;
import java.util.UUID;

/** Truy vấn chi tiết JSON snapshot của một phiên bản cụ thể. */
public record VersionDetailQuery(UUID diagramId, UUID versionId, Caller caller) {
}
