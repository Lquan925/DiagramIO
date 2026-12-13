package com.diagramio.domain.diagram;

import java.util.UUID;

/** Truy vấn danh sách sơ đồ cá nhân theo phân trang offset (CQRS Read Side). */
public record OwnerDiagramsQuery(
        UUID ownerId,
        DiagramType diagramType,
        String title,
        int page,
        int size) {
}
