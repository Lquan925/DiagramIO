package com.diagramio.infrastructure.share;

import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.share.DiagramShare;
import com.diagramio.domain.share.DiagramShareRepository;
import com.diagramio.domain.share.SharePage;
import com.diagramio.domain.share.ShareStatusFilter;
import com.diagramio.infrastructure.cache.ReadCache;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Repository;

@Repository
public class DiagramShareRepositoryAdapter implements DiagramShareRepository {

    private static final Sort DEFAULT_SORT = Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"));

    private final DiagramShareJpaRepository jpaRepository;
    private final DiagramShareMapper mapper;
    private final ReadCache cache;

    public DiagramShareRepositoryAdapter(DiagramShareJpaRepository jpaRepository, DiagramShareMapper mapper,
                                         ReadCache cache) {
        this.jpaRepository = jpaRepository;
        this.mapper = mapper;
        this.cache = cache;
    }

    @Override
    public SharePage findByDiagramId(UUID diagramId, ShareStatusFilter status, Instant now, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size, DEFAULT_SORT);
        Page<DiagramShareEntity> result = switch (status) {
            case ALL -> jpaRepository.findByDiagramId(diagramId, pageable);
            case ACTIVE -> jpaRepository.findActiveByDiagramId(diagramId, now, pageable);
            case EXPIRED -> jpaRepository.findExpiredByDiagramId(diagramId, now, pageable);
        };
        List<DiagramShare> content = result.getContent().stream().map(mapper::toDomain).toList();
        return new SharePage(content, result.getTotalElements());
    }

    @Override
    public Optional<DiagramShare> findById(UUID id) {
        return jpaRepository.findById(id).map(mapper::toDomain);
    }

    @Override
    public Optional<DiagramShare> findByShareToken(String shareToken) {
        return cache.findShare(shareToken, () -> jpaRepository.findByShareToken(shareToken).map(mapper::toDomain));
    }

    @Override
    public DiagramShare save(DiagramShare share) {
        DiagramShareEntity entity = mapper.toEntity(share);
        DiagramShareEntity saved = jpaRepository.save(entity);
        cache.shareChanged(saved.getShareToken());
        return mapper.toDomain(saved);
    }

    @Override
    public boolean updateRole(UUID shareId, UUID diagramId, ShareRole role) {
        boolean updated = jpaRepository.updateRole(shareId, diagramId, role.value()) == 1;
        if (updated) {
            cache.shareChangedById(shareId);
        }
        return updated;
    }

    @Override
    public void deleteById(UUID id) {
        jpaRepository.deleteById(id);
        cache.shareChangedById(id);
    }

    @Override
    public boolean existsByShareToken(String shareToken) {
        return jpaRepository.existsByShareToken(shareToken);
    }
}
