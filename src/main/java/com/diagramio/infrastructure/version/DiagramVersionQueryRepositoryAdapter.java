package com.diagramio.infrastructure.version;

import com.diagramio.domain.version.DiagramVersion;
import com.diagramio.domain.version.DiagramVersionQueryRepository;
import com.diagramio.domain.version.DiagramVersionSummary;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Adapter phía Đọc (CQRS Read Adapter) cài đặt {@link DiagramVersionQueryRepository}.
 * Chạy giao dịch chỉ đọc (readOnly = true) để sẵn sàng định tuyến sang Read Replica khi truy vấn lịch sử phiên bản.
 */
@Repository
public class DiagramVersionQueryRepositoryAdapter implements DiagramVersionQueryRepository {

    private final DiagramVersionJpaRepository jpaRepository;

    public DiagramVersionQueryRepositoryAdapter(DiagramVersionJpaRepository jpaRepository) {
        this.jpaRepository = Objects.requireNonNull(jpaRepository, "jpaRepository must not be null");
    }

    @Override
    @Transactional(readOnly = true)
    public List<DiagramVersionSummary> findByDiagramId(UUID diagramId, int page, int size) {
        return jpaRepository.findByDiagramIdOrderByVersionNumberDesc(diagramId, PageRequest.of(page, size));
    }

    @Override
    @Transactional(readOnly = true)
    public long countByDiagramId(UUID diagramId) {
        return jpaRepository.countByDiagramId(diagramId);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId) {
        return jpaRepository.findByIdAndDiagramId(id, diagramId).map(DiagramVersionEntity::toDomain);
    }
}
