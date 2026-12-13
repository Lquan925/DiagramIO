package com.diagramio.domain.diagram;

import java.util.Optional;
import java.util.UUID;

/**
 * Cổng đọc dữ liệu sơ đồ (CQRS Read Port).
 * Hoàn toàn chỉ đọc (read-only): phục vụ đọc chi tiết qua cache và các truy vấn danh sách dùng projection nhẹ.
 */
public interface DiagramQueryRepository {

    Optional<Diagram> findById(UUID id);

    /** diagramType null = không lọc theo loại; title rỗng = không tìm theo tên. */
    DiagramPage findByOwnerId(UUID ownerId, DiagramType diagramType, String title, int page, int size);

    DiagramPage findPublicDiagrams(int page, int size);

    /** Phân trang theo con trỏ cho danh sách sơ đồ cá nhân, bỏ qua câu lệnh count(*). */
    DiagramCursorPage findByOwnerIdCursor(UUID ownerId, DiagramType diagramType, String title,
                                          DiagramCursor cursor, int size);

    /** Phân trang theo con trỏ cho danh sách sơ đồ công khai, bỏ qua câu lệnh count(*). */
    DiagramCursorPage findPublicDiagramsCursor(DiagramCursor cursor, int size);
}
