package com.diagramio.domain.version;

import java.util.Optional;
import java.util.UUID;

/**
 * Cổng phía Ghi (CQRS Command Port) cho lịch sử phiên bản sơ đồ.
 * Chỉ chứa các thao tác khóa dòng, thêm snapshot bất biến mới, đọc snapshot đích để khôi phục
 * và lấy số thứ tự phiên bản lớn nhất trong transaction ghi.
 */
public interface DiagramVersionCommandRepository {

    /**
     * Khóa dòng sơ đồ đến hết transaction hiện tại. Các yêu cầu lưu/khôi phục phiên bản
     * của cùng một sơ đồ vì vậy xếp hàng lần lượt thay vì tranh nhau số thứ tự rồi bị 409.
     */
    void lockDiagram(UUID diagramId);

    /** Thêm snapshot mới; ném ConflictException nếu versionNumber đã tồn tại cho sơ đồ. */
    DiagramVersion save(DiagramVersion version);

    /** Đọc lại snapshot gốc trong cùng transaction ghi để khôi phục. */
    Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId);

    /** Số thứ tự snapshot lớn nhất của sơ đồ, 0 nếu chưa có. */
    int maxVersionNumber(UUID diagramId);
}
