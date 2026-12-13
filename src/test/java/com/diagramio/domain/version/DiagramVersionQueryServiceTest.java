package com.diagramio.domain.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramQueryRepository;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.NotFoundException;
import com.diagramio.domain.exception.UnauthorizedException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DiagramVersionQueryServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T09:00:00Z");
    private static final DiagramData DATA = DiagramData.fromStorage("{\"nodes\":[{\"id\":\"n1\"}],\"edges\":[]}");

    private final DiagramQueryRepository diagramRepository = mock(DiagramQueryRepository.class);
    private final DiagramVersionQueryRepository versionRepository = mock(DiagramVersionQueryRepository.class);
    private final DiagramVersionQueryService queryService =
            new DiagramVersionQueryService(diagramRepository, versionRepository);

    private final UUID ownerId = UUID.randomUUID();
    private final UUID diagramId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        Diagram diagram = new Diagram(diagramId, "Orders", DiagramType.ERD, DATA, 2, true,
                ownerId, ownerId, NOW, NOW);
        when(diagramRepository.findById(diagramId)).thenReturn(Optional.of(diagram));
    }

    @Test
    void listVersionsDelegatesToQueryRepositoryForAuthorizedViewers() {
        UUID versionId = UUID.randomUUID();
        DiagramVersionSummary summary = new DiagramVersionSummary(versionId, 2, "v2", ownerId, NOW);
        when(versionRepository.countByDiagramId(diagramId)).thenReturn(1L);
        when(versionRepository.findByDiagramId(diagramId, 0, 10)).thenReturn(List.of(summary));

        VersionHistoryPage page = queryService.listVersions(
                new VersionHistoryQuery(diagramId, Caller.shareToken(diagramId, ShareRole.VIEW), 0, 10));

        assertThat(page.content()).containsExactly(summary);
        assertThat(page.totalElements()).isEqualTo(1L);
        verify(versionRepository).findByDiagramId(diagramId, 0, 10);
    }

    @Test
    void listVersionsSkipsPageQueryWhenPageExceedsTotal() {
        when(versionRepository.countByDiagramId(diagramId)).thenReturn(15L);

        VersionHistoryPage page = queryService.listVersions(
                new VersionHistoryQuery(diagramId, Caller.user(ownerId), 5, 10));

        assertThat(page.content()).isEmpty();
        assertThat(page.totalElements()).isEqualTo(15L);
        verify(versionRepository, never()).findByDiagramId(any(), anyInt(), anyInt());
    }

    @Test
    void getVersionEnforcesViewHistoryPermissionsAndNotFound() {
        UUID versionId = UUID.randomUUID();
        DiagramVersion expected = new DiagramVersion(versionId, diagramId, 1, DATA, "v1", ownerId, NOW);
        when(versionRepository.findByIdAndDiagramId(versionId, diagramId)).thenReturn(Optional.of(expected));

        assertThat(queryService.getVersion(new VersionDetailQuery(diagramId, versionId, Caller.user(ownerId))))
                .isEqualTo(expected);

        assertThatThrownBy(() -> queryService.getVersion(
                new VersionDetailQuery(diagramId, versionId, Caller.anonymous())))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> queryService.getVersion(
                new VersionDetailQuery(diagramId, versionId, Caller.user(UUID.randomUUID()))))
                .isInstanceOf(ForbiddenException.class);

        UUID missingId = UUID.randomUUID();
        when(versionRepository.findByIdAndDiagramId(missingId, diagramId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> queryService.getVersion(
                new VersionDetailQuery(diagramId, missingId, Caller.user(ownerId))))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void validatesBoundsAndNullQueriesWithoutCallingVersionRepository() {
        assertThatThrownBy(() -> queryService.listVersions((VersionHistoryQuery) null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.getVersion((VersionDetailQuery) null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.listVersions(
                new VersionHistoryQuery(diagramId, Caller.user(ownerId), -1, 10)))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.listVersions(
                new VersionHistoryQuery(diagramId, Caller.user(ownerId), 0, DiagramVersionQueryService.MAX_PAGE_SIZE + 1)))
                .isInstanceOf(InvalidInputException.class);

        verifyNoInteractions(versionRepository);
    }
}
