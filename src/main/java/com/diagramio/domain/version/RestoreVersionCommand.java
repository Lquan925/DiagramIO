package com.diagramio.domain.version;

import com.diagramio.domain.access.Caller;
import java.util.UUID;

/** Lệnh khôi phục sơ đồ về một phiên bản đã lưu trước đó. */
public record RestoreVersionCommand(UUID diagramId, UUID versionId, int expectedVersion, Caller caller) {
}
