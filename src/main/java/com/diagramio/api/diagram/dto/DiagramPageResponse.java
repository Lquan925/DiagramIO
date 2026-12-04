package com.diagramio.api.diagram.dto;

import com.diagramio.domain.diagram.DiagramCursorPage;
import com.diagramio.domain.diagram.DiagramPage;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * Phản hồi danh sách sơ đồ cho cả hai chế độ phân trang:
 * offset gồm page, size, totalElements, totalPages và cursor gồm size, hasNext, nextCursor.
 */
@JsonInclude(Include.NON_NULL)
public record DiagramPageResponse(
        List<DiagramSummaryResponse> content,
        @Schema(description = "Chỉ số trang hiện tại ở chế độ offset")
        Integer page,
        int size,
        @Schema(description = "Tổng số phần tử ở chế độ offset")
        Long totalElements,
        @Schema(description = "Tổng số trang ở chế độ offset")
        Integer totalPages,
        @Schema(description = "Còn trang tiếp theo hay không ở chế độ cursor")
        Boolean hasNext,
        @Schema(description = "Con trỏ cho trang tiếp theo, bỏ qua ở trang cuối ở chế độ cursor")
        String nextCursor) {

    public static DiagramPageResponse fromOffset(DiagramPage result, int page, int size) {
        List<DiagramSummaryResponse> content = result.content().stream()
                .map(DiagramSummaryResponse::from)
                .toList();
        long total = result.totalElements();
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / size);
        return new DiagramPageResponse(content, page, size, total, totalPages, null, null);
    }

    public static DiagramPageResponse fromCursor(DiagramCursorPage result, int size) {
        List<DiagramSummaryResponse> content = result.content().stream()
                .map(DiagramSummaryResponse::from)
                .toList();
        String nextCursor = result.nextCursor() == null ? null : result.nextCursor().encode();
        return new DiagramPageResponse(content, null, size, null, null, result.hasNext(), nextCursor);
    }
}
