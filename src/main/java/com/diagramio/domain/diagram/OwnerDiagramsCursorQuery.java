package com.diagramio.domain.diagram;

import java.util.UUID;

/** Truy vấn danh sách sơ đồ cá nhân theo con trỏ keyset (CQRS Read Side). */
public record OwnerDiagramsCursorQuery(
        UUID ownerId,
        DiagramType diagramType,
        String title,
        DiagramCursor cursor,
        int size) {
}
