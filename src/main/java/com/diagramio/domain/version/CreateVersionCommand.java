package com.diagramio.domain.version;

import com.diagramio.domain.access.Caller;
import java.util.UUID;

/** Lệnh tạo snapshot bất biến mới cho một sơ đồ. */
public record CreateVersionCommand(UUID diagramId, String note, Integer expectedVersion, Caller caller) {
}
