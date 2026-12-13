package com.diagramio.infrastructure.version;

import com.diagramio.domain.version.DiagramVersion;
import com.diagramio.domain.version.DiagramVersionRepository;
import com.diagramio.domain.version.DiagramVersionSummary;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

/**
 * Adapter tổng hợp cho {@link DiagramVersionRepository}, giữ tương thích với integration test,
 * ủy quyền thao tác ghi sang {@link DiagramVersionCommandRepositoryAdapter} và thao tác đọc sang
 * {@link DiagramVersionQueryRepositoryAdapter}.
 */
@Repository
public class DiagramVersionRepositoryAdapter implements DiagramVersionRepository {

    private final DiagramVersionCommandRepositoryAdapter commandAdapter;
    private final DiagramVersionQueryRepositoryAdapter queryAdapter;

    public DiagramVersionRepositoryAdapter(DiagramVersionJpaRepository jpaRepository, EntityManager entityManager) {
        this(new DiagramVersionCommandRepositoryAdapter(jpaRepository, entityManager),
                new DiagramVersionQueryRepositoryAdapter(jpaRepository));
    }

    public DiagramVersionRepositoryAdapter(DiagramVersionCommandRepositoryAdapter commandAdapter,
                                           DiagramVersionQueryRepositoryAdapter queryAdapter) {
        this.commandAdapter = Objects.requireNonNull(commandAdapter, "commandAdapter must not be null");
        this.queryAdapter = Objects.requireNonNull(queryAdapter, "queryAdapter must not be null");
    }

    @Autowired
    public DiagramVersionRepositoryAdapter(
            ObjectProvider<DiagramVersionCommandRepositoryAdapter> commandAdapterProvider,
            ObjectProvider<DiagramVersionQueryRepositoryAdapter> queryAdapterProvider,
            DiagramVersionJpaRepository jpaRepository,
            EntityManager entityManager) {
        this(commandAdapterProvider.getIfAvailable(
                        () -> new DiagramVersionCommandRepositoryAdapter(jpaRepository, entityManager)),
                queryAdapterProvider.getIfAvailable(
                        () -> new DiagramVersionQueryRepositoryAdapter(jpaRepository)));
    }

    @Override
    public void lockDiagram(UUID diagramId) {
        commandAdapter.lockDiagram(diagramId);
    }

    @Override
    public DiagramVersion save(DiagramVersion version) {
        return commandAdapter.save(version);
    }

    @Override
    public List<DiagramVersionSummary> findByDiagramId(UUID diagramId, int page, int size) {
        return queryAdapter.findByDiagramId(diagramId, page, size);
    }

    @Override
    public long countByDiagramId(UUID diagramId) {
        return queryAdapter.countByDiagramId(diagramId);
    }

    @Override
    public Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId) {
        return queryAdapter.findByIdAndDiagramId(id, diagramId);
    }

    @Override
    public int maxVersionNumber(UUID diagramId) {
        return commandAdapter.maxVersionNumber(diagramId);
    }
}
