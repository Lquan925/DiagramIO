package com.diagramio.domain.diagram;

/** Truy vấn danh sách sơ đồ công khai theo con trỏ keyset (CQRS Read Side). */
public record PublicDiagramsCursorQuery(DiagramCursor cursor, int size) {
}
