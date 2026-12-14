package com.diagramio.infrastructure.diagram;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCursor;
import com.diagramio.domain.diagram.DiagramCursorPage;
import com.diagramio.domain.diagram.DiagramPage;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.infrastructure.cache.ReadCache;
import jakarta.persistence.EntityManager;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

/**
 * Adapter tổng hợp cho {@link DiagramRepository} dùng bởi các module liên quan như Share và Version,
 * ủy quyền thao tác ghi sang {@link DiagramCommandRepositoryAdapter} và thao tác đọc sang {@link DiagramQueryRepositoryAdapter}.
 */
@Repository
public class DiagramRepositoryAdapter implements DiagramRepository {

    private final DiagramCommandRepositoryAdapter commandAdapter;
    private final DiagramQueryRepositoryAdapter queryAdapter;

    public DiagramRepositoryAdapter(DiagramJpaRepository repository, DiagramMapper mapper,
                                    EntityManager entityManager, ReadCache cache) {
        this(new DiagramCommandRepositoryAdapter(repository, mapper, cache),
                new DiagramQueryRepositoryAdapter(repository, mapper, entityManager, cache));
    }

    public DiagramRepositoryAdapter(DiagramCommandRepositoryAdapter commandAdapter,
                                    DiagramQueryRepositoryAdapter queryAdapter) {
        this.commandAdapter = Objects.requireNonNull(commandAdapter, "commandAdapter must not be null");
        this.queryAdapter = Objects.requireNonNull(queryAdapter, "queryAdapter must not be null");
    }

    @Autowired
    public DiagramRepositoryAdapter(ObjectProvider<DiagramCommandRepositoryAdapter> commandAdapterProvider,
                                    ObjectProvider<DiagramQueryRepositoryAdapter> queryAdapterProvider,
                                    DiagramJpaRepository repository,
                                    DiagramMapper mapper,
                                    EntityManager entityManager,
                                    ReadCache cache) {
        this(commandAdapterProvider.getIfAvailable(
                        () -> new DiagramCommandRepositoryAdapter(repository, mapper, cache)),
                queryAdapterProvider.getIfAvailable(
                        () -> new DiagramQueryRepositoryAdapter(repository, mapper, entityManager, cache)));
    }

    @Override
    public Diagram save(Diagram diagram) {
        return commandAdapter.save(diagram);
    }

    @Override
    public Optional<Diagram> findById(UUID id) {
        return queryAdapter.findById(id);
    }

    @Override
    public DiagramPage findByOwnerId(UUID ownerId, DiagramType diagramType, String title, int page, int size) {
        return queryAdapter.findByOwnerId(ownerId, diagramType, title, page, size);
    }

    @Override
    public DiagramPage findPublicDiagrams(int page, int size) {
        return queryAdapter.findPublicDiagrams(page, size);
    }

    @Override
    public DiagramCursorPage findByOwnerIdCursor(UUID ownerId, DiagramType diagramType, String title,
                                                 DiagramCursor cursor, int size) {
        return queryAdapter.findByOwnerIdCursor(ownerId, diagramType, title, cursor, size);
    }

    @Override
    public DiagramCursorPage findPublicDiagramsCursor(DiagramCursor cursor, int size) {
        return queryAdapter.findPublicDiagramsCursor(cursor, size);
    }

    @Override
    public void deleteById(UUID id) {
        commandAdapter.deleteById(id);
    }
}
