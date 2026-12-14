package com.diagramio.infrastructure.version;

import com.diagramio.domain.exception.ConflictException;
import com.diagramio.domain.version.DiagramVersion;
import com.diagramio.domain.version.DiagramVersionCommandRepository;
import io.github.resilience4j.retry.annotation.Retry;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.stereotype.Repository;

/**
 * Adapter phía Ghi CQRS Write Adapter cài đặt {@link DiagramVersionCommandRepository}.
 * Chịu trách nhiệm khóa dòng sơ đồ, lưu snapshot bất biến bằng persist/flush và đọc snapshot đích trong transaction ghi.
 */
@Repository
public class DiagramVersionCommandRepositoryAdapter implements DiagramVersionCommandRepository {

    private final DiagramVersionJpaRepository jpaRepository;
    private final EntityManager entityManager;

    public DiagramVersionCommandRepositoryAdapter(DiagramVersionJpaRepository jpaRepository,
                                                  EntityManager entityManager) {
        this.jpaRepository = Objects.requireNonNull(jpaRepository, "jpaRepository must not be null");
        this.entityManager = Objects.requireNonNull(entityManager, "entityManager must not be null");
    }

    @Override
    public void lockDiagram(UUID diagramId) {
        jpaRepository.lockDiagramRow(diagramId);
    }

    @Override
    public DiagramVersion save(DiagramVersion version) {
        // Dùng persist thay vì merge: snapshot chỉ được thêm mới, không bao giờ ghi đè
        DiagramVersionEntity entity = DiagramVersionEntity.fromDomain(version);
        try {
            entityManager.persist(entity);
            entityManager.flush();
        } catch (PersistenceException ex) {
            // Lưới an toàn: bình thường lockDiagram đã xếp hàng các yêu cầu nên không trùng số thứ tự
            if (ex instanceof ConstraintViolationException || ex.getCause() instanceof ConstraintViolationException) {
                throw new ConflictException("Another version was saved at the same time, please retry");
            }
            throw ex;
        }
        return entity.toDomain();
    }

    @Override
    @Retry(name = "idempotentRead")
    public Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId) {
        return jpaRepository.findByIdAndDiagramId(id, diagramId).map(DiagramVersionEntity::toDomain);
    }

    @Override
    public int maxVersionNumber(UUID diagramId) {
        return jpaRepository.maxVersionNumber(diagramId);
    }
}
