package com.diagramio.domain.diagram;

import java.util.Optional;
import java.util.UUID;

/**
 * Cổng ghi dữ liệu sơ đồ (CQRS Write Port).
 * Chỉ phục vụ nạp aggregate để kiểm tra bất biến/phân quyền, lưu thay đổi kèm khóa @Version và xóa sơ đồ.
 */
public interface DiagramCommandRepository {

    Diagram save(Diagram diagram);

    Optional<Diagram> findById(UUID id);

    void deleteById(UUID id);
}
