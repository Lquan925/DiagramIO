package com.diagramio.domain.share;

import java.util.List;

/** Trang danh sách liên kết chia sẻ kèm tổng số bản ghi khớp bộ lọc. */
public record SharePage(List<DiagramShare> content, long totalElements) {
    public SharePage {
        content = List.copyOf(content);
    }
}
