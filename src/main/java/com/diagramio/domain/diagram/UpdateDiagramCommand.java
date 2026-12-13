package com.diagramio.domain.diagram;

import com.diagramio.domain.access.Caller;
import java.util.UUID;

/** Lệnh cập nhật nội dung và metadata sơ đồ kèm kiểm tra khóa lạc quan (CQRS Write Side). */
public record UpdateDiagramCommand(
        UUID diagramId,
        String title,
        DiagramType diagramType,
        DiagramData data,
        boolean isPublic,
        Caller caller,
        Integer expectedVersion) {
}
