package com.diagramio.infrastructure.version;

import com.diagramio.domain.version.DiagramVersion;
import com.diagramio.domain.version.DiagramVersionQueryRepository;
import com.diagramio.domain.version.DiagramVersionSummary;
import io.github.resilience4j.retry.annotation.Retry;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Adapter phía Đọc CQRS Read Adapter cài đặt {@link DiagramVersionQueryRepository}.
 * Chạy giao dịch chỉ đọc với readOnly = true để sẵn sàng định tuyến sang Read Replica khi truy vấn lịch sử phiên bản.
 */
@Repository
public class DiagramVersionQueryRepositoryAdapter implements DiagramVersionQueryRepository {

    private final DiagramVersionJpaRepository jpaRepository;

    public DiagramVersionQueryRepositoryAdapter(DiagramVersionJpaRepository jpaRepository) {
        this.jpaRepository = Objects.requireNonNull(jpaRepository, "jpaRepository must not be null");
    }

    @Override
    @Retry(name = "idempotentRead")
    @Transactional(readOnly = true)
    public List<DiagramVersionSummary> findByDiagramId(UUID diagramId, int page, int size) {
        return jpaRepository.findByDiagramIdOrderByVersionNumberDesc(diagramId, PageRequest.of(page, size));
    }

    @Override
    @Retry(name = "idempotentRead")
    @Transactional(readOnly = true)
    public long countByDiagramId(UUID diagramId) {
        return jpaRepository.countByDiagramId(diagramId);
    }

    @Override
    @Retry(name = "idempotentRead")
    @Transactional(readOnly = true)
    public Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId) {
        return jpaRepository.findByIdAndDiagramId(id, diagramId).map(DiagramVersionEntity::toDomain);
    }
}
