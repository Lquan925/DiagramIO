package com.diagramio.domain.diagram;

import com.diagramio.domain.access.Caller;
import java.util.UUID;

/** Lệnh xóa sơ đồ (CQRS Write Side). */
public record DeleteDiagramCommand(UUID diagramId, Caller caller) {
}
