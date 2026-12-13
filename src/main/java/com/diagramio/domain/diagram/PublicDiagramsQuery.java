package com.diagramio.domain.diagram;

/** Truy vấn danh sách sơ đồ công khai theo phân trang offset (CQRS Read Side). */
public record PublicDiagramsQuery(int page, int size) {
}
