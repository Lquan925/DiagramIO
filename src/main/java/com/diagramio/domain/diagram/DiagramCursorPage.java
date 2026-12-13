package com.diagramio.domain.diagram;

import java.util.List;

/** Trang kết quả phân trang theo con trỏ, không cần truy vấn đếm tổng số bản ghi. */
public record DiagramCursorPage(List<DiagramSummary> content, boolean hasNext, DiagramCursor nextCursor) {

    public DiagramCursorPage {
        content = List.copyOf(content);
    }

    /** Tạo trang kết quả từ danh sách đã lấy dư tối đa 1 phần tử. */
    public static DiagramCursorPage fromWindow(List<DiagramSummary> fetched, int size) {
        boolean hasNext = fetched.size() > size;
        List<DiagramSummary> pageContent = hasNext ? fetched.subList(0, size) : fetched;
        DiagramCursor nextCursor = hasNext && !pageContent.isEmpty()
                ? DiagramCursor.from(pageContent.getLast())
                : null;
        return new DiagramCursorPage(pageContent, hasNext, nextCursor);
    }
}
