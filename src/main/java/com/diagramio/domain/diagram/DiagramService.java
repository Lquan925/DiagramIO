package com.diagramio.domain.diagram;

import com.diagramio.domain.access.Caller;
import java.util.Objects;
import java.util.UUID;

/**
 * Facade giữ tương thích ngược cho các caller cũ, ủy quyền rạch ròi sang {@link DiagramCommandService} (ghi)
 * và {@link DiagramQueryService} (đọc) theo mẫu CQRS.
 */
public class DiagramService {

    public static final int MAX_PAGE_SIZE = DiagramQueryService.MAX_PAGE_SIZE;

    private final DiagramCommandService commandService;
    private final DiagramQueryService queryService;

    public DiagramService(DiagramRepository repository) {
        Objects.requireNonNull(repository, "repository must not be null");
        this.commandService = new DiagramCommandService(new DiagramCommandRepository() {
            @Override
            public Diagram save(Diagram diagram) {
                return repository.save(diagram);
            }

            @Override
            public java.util.Optional<Diagram> findById(UUID id) {
                return repository.findById(id);
            }

            @Override
            public void deleteById(UUID id) {
                repository.deleteById(id);
            }
        });
        this.queryService = new DiagramQueryService(new DiagramQueryRepository() {
            @Override
            public java.util.Optional<Diagram> findById(UUID id) {
                return repository.findById(id);
            }

            @Override
            public DiagramPage findByOwnerId(UUID ownerId, DiagramType diagramType, String title, int page, int size) {
                return repository.findByOwnerId(ownerId, diagramType, title, page, size);
            }

            @Override
            public DiagramPage findPublicDiagrams(int page, int size) {
                return repository.findPublicDiagrams(page, size);
            }

            @Override
            public DiagramCursorPage findByOwnerIdCursor(UUID ownerId, DiagramType diagramType, String title,
                                                         DiagramCursor cursor, int size) {
                return repository.findByOwnerIdCursor(ownerId, diagramType, title, cursor, size);
            }

            @Override
            public DiagramCursorPage findPublicDiagramsCursor(DiagramCursor cursor, int size) {
                return repository.findPublicDiagramsCursor(cursor, size);
            }
        });
    }

    public DiagramService(DiagramCommandService commandService, DiagramQueryService queryService) {
        this.commandService = Objects.requireNonNull(commandService, "commandService must not be null");
        this.queryService = Objects.requireNonNull(queryService, "queryService must not be null");
    }

    public Diagram createDiagram(Diagram diagram) {
        return commandService.createDiagram(diagram);
    }

    public Diagram updateDiagram(UUID id, String title, DiagramType diagramType, DiagramData data,
                                 boolean isPublic, Caller caller, Integer requestVersion) {
        return commandService.updateDiagram(id, title, diagramType, data, isPublic, caller, requestVersion);
    }

    public void deleteDiagram(UUID id, Caller caller) {
        commandService.deleteDiagram(id, caller);
    }

    public Diagram getDiagramById(UUID id, Caller caller) {
        return queryService.getDiagramById(id, caller);
    }

    public DiagramPage getDiagramsByOwner(UUID ownerId, DiagramType diagramType, String title,
                                          int page, int size) {
        return queryService.getDiagramsByOwner(ownerId, diagramType, title, page, size);
    }

    public DiagramPage getPublicDiagrams(int page, int size) {
        return queryService.getPublicDiagrams(page, size);
    }

    public DiagramCursorPage getDiagramsByOwnerCursor(UUID ownerId, DiagramType diagramType, String title,
                                                      DiagramCursor cursor, int size) {
        return queryService.getDiagramsByOwnerCursor(ownerId, diagramType, title, cursor, size);
    }

    public DiagramCursorPage getPublicDiagramsCursor(DiagramCursor cursor, int size) {
        return queryService.getPublicDiagramsCursor(cursor, size);
    }
}
