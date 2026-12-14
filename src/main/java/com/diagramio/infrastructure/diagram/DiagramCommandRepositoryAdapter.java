package com.diagramio.infrastructure.diagram;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import com.diagramio.infrastructure.cache.ReadCache;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.retry.annotation.Retry;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Repository;

/**
 * Adapter phía Ghi CQRS Write Adapter cài đặt {@link DiagramCommandRepository}.
 * Chịu trách nhiệm lưu JPA Entity kèm kiểm tra khóa lạc quan @Version và vô hiệu hóa {@link ReadCache}.
 */
@Repository
public class DiagramCommandRepositoryAdapter implements DiagramCommandRepository {

    private final DiagramJpaRepository repository;
    private final DiagramMapper mapper;
    private final ReadCache cache;

    public DiagramCommandRepositoryAdapter(DiagramJpaRepository repository,
                                           DiagramMapper mapper,
                                           ReadCache cache) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.cache = Objects.requireNonNull(cache, "cache must not be null");
    }

    /**
     * Ghi ngay bằng saveAndFlush để @Version kiểm tra và tăng version trong cùng lời gọi:
     * nếu người khác vừa ghi trước thì trả về 409 thay vì lỗi lúc commit.
     */
    @Override
    @Bulkhead(name = "diagramWrite", type = Bulkhead.Type.SEMAPHORE)
    public Diagram save(Diagram diagram) {
        try {
            Diagram saved = mapper.toDomain(repository.saveAndFlush(mapper.toEntity(diagram)));
            cache.diagramChanged(saved.getId());
            return saved;
        } catch (OptimisticLockingFailureException ex) {
            Integer currentVersion = repository.findById(diagram.getId()).map(DiagramEntity::getVersion).orElse(null);
            throw new OptimisticLockConflictException(diagram.getId(), diagram.getVersion(), currentVersion);
        }
    }

    @Override
    @Retry(name = "idempotentRead")
    public Optional<Diagram> findById(UUID id) {
        return cache.findDiagram(id, () -> repository.findById(id).map(mapper::toDomain));
    }

    @Override
    public void deleteById(UUID id) {
        repository.deleteById(id);
        cache.diagramDeleted(id);
    }
}
