package com.diagramio.domain.diagram;

import java.util.UUID;

/** Lệnh tạo mới một sơ đồ (CQRS Write Side). */
public record CreateDiagramCommand(String title, DiagramType diagramType, UUID ownerId) {
}
