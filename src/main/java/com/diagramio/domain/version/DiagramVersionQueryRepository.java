package com.diagramio.domain.version;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Cổng phía Đọc (CQRS Query Port) cho lịch sử phiên bản sơ đồ.
 * Chỉ cung cấp các thao tác tra cứu danh sách metadata và xem chi tiết snapshot (read-only).
 */
public interface DiagramVersionQueryRepository {

    /** Các snapshot metadata của sơ đồ, mới nhất trước (không kéo cột JSONB data). */
    List<DiagramVersionSummary> findByDiagramId(UUID diagramId, int page, int size);

    long countByDiagramId(UUID diagramId);

    Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId);
}
