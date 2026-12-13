package com.diagramio.domain.version;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.diagram.DiagramCursor;
import com.diagramio.domain.diagram.DiagramCursorPage;
import com.diagramio.domain.diagram.DiagramPage;
import com.diagramio.domain.diagram.DiagramQueryRepository;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.diagram.DiagramType;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Facade giữ tương thích ngược cho các caller/integration test cũ, ủy quyền rạch ròi sang
 * {@link DiagramVersionCommandService} (ghi) và {@link DiagramVersionQueryService} (đọc) theo mẫu CQRS.
 */
public class DiagramVersionService {

    public static final int MAX_NOTE_LENGTH = DiagramVersionCommandService.MAX_NOTE_LENGTH;

    private final DiagramVersionCommandService commandService;
    private final DiagramVersionQueryService queryService;

    public DiagramVersionService(DiagramRepository diagramRepository,
                                 DiagramVersionRepository versionRepository,
                                 TransactionRunner transactionRunner,
                                 Clock clock) {
        Objects.requireNonNull(diagramRepository, "diagramRepository must not be null");
        Objects.requireNonNull(versionRepository, "versionRepository must not be null");
        this.commandService = new DiagramVersionCommandService(
                new DiagramCommandRepository() {
                    @Override
                    public Diagram save(Diagram diagram) {
                        return diagramRepository.save(diagram);
                    }

                    @Override
                    public Optional<Diagram> findById(UUID id) {
                        return diagramRepository.findById(id);
                    }

                    @Override
                    public void deleteById(UUID id) {
                        diagramRepository.deleteById(id);
                    }
                },
                new DiagramVersionCommandRepository() {
                    @Override
                    public void lockDiagram(UUID diagramId) {
                        versionRepository.lockDiagram(diagramId);
                    }

                    @Override
                    public DiagramVersion save(DiagramVersion version) {
                        return versionRepository.save(version);
                    }

                    @Override
                    public Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId) {
                        return versionRepository.findByIdAndDiagramId(id, diagramId);
                    }

                    @Override
                    public int maxVersionNumber(UUID diagramId) {
                        return versionRepository.maxVersionNumber(diagramId);
                    }
                },
                transactionRunner,
                clock);
        this.queryService = new DiagramVersionQueryService(
                new DiagramQueryRepository() {
                    @Override
                    public Optional<Diagram> findById(UUID id) {
                        return diagramRepository.findById(id);
                    }

                    @Override
                    public DiagramPage findByOwnerId(UUID ownerId, DiagramType diagramType, String title,
                                                     int page, int size) {
                        return diagramRepository.findByOwnerId(ownerId, diagramType, title, page, size);
                    }

                    @Override
                    public DiagramPage findPublicDiagrams(int page, int size) {
                        return diagramRepository.findPublicDiagrams(page, size);
                    }

                    @Override
                    public DiagramCursorPage findByOwnerIdCursor(UUID ownerId, DiagramType diagramType, String title,
                                                                 DiagramCursor cursor, int size) {
                        return diagramRepository.findByOwnerIdCursor(ownerId, diagramType, title, cursor, size);
                    }

                    @Override
                    public DiagramCursorPage findPublicDiagramsCursor(DiagramCursor cursor, int size) {
                        return diagramRepository.findPublicDiagramsCursor(cursor, size);
                    }
                },
                new DiagramVersionQueryRepository() {
                    @Override
                    public List<DiagramVersionSummary> findByDiagramId(UUID diagramId, int page, int size) {
                        return versionRepository.findByDiagramId(diagramId, page, size);
                    }

                    @Override
                    public long countByDiagramId(UUID diagramId) {
                        return versionRepository.countByDiagramId(diagramId);
                    }

                    @Override
                    public Optional<DiagramVersion> findByIdAndDiagramId(UUID id, UUID diagramId) {
                        return versionRepository.findByIdAndDiagramId(id, diagramId);
                    }
                });
    }

    public DiagramVersionService(DiagramVersionCommandService commandService,
                                 DiagramVersionQueryService queryService) {
        this.commandService = Objects.requireNonNull(commandService, "commandService must not be null");
        this.queryService = Objects.requireNonNull(queryService, "queryService must not be null");
    }

    public VersionHistoryPage listVersions(UUID diagramId, Caller caller, int page, int size) {
        return queryService.listVersions(diagramId, caller, page, size);
    }

    public DiagramVersion getVersion(UUID diagramId, UUID versionId, Caller caller) {
        return queryService.getVersion(diagramId, versionId, caller);
    }

    public DiagramVersion createVersion(UUID diagramId, String note, Integer expectedVersion, Caller caller) {
        return commandService.createVersion(diagramId, note, expectedVersion, caller);
    }

    public RestoreResult restore(UUID diagramId, UUID versionId, int expectedVersion, Caller caller) {
        return commandService.restore(diagramId, versionId, expectedVersion, caller);
    }
}
