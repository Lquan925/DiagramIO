package com.diagramio.domain.diagram;

import java.util.Optional;
import java.util.UUID;

public interface DiagramRepository {
    Diagram save(Diagram diagram);

    Optional<Diagram> findById(UUID id);

    /** diagramType null = không lọc theo loại; title rỗng = không tìm theo tên. */
    DiagramPage findByOwnerId(UUID ownerId, DiagramType diagramType, String title, int page, int size);

    DiagramPage findPublicDiagrams(int page, int size);

    /** Phân trang theo con trỏ cho danh sách sơ đồ cá nhân, bỏ qua câu lệnh count(*). */
    DiagramCursorPage findByOwnerIdCursor(UUID ownerId, DiagramType diagramType, String title,
        DiagramCursor cursor, int size);

    /** Phân trang theo con trỏ cho danh sách sơ đồ công khai, bỏ qua câu lệnh count(*). */
    DiagramCursorPage findPublicDiagramsCursor(DiagramCursor cursor, int size);

    void deleteById(UUID id);
}
