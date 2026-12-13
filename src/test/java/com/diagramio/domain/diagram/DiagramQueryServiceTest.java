package com.diagramio.domain.diagram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.UnauthorizedException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DiagramQueryServiceTest {

    private static final UUID OWNER_ID = UUID.randomUUID();
    private static final UUID DIAGRAM_ID = UUID.randomUUID();

    private DiagramQueryRepository repository;
    private DiagramQueryService queryService;

    @BeforeEach
    void setUp() {
        repository = mock(DiagramQueryRepository.class);
        queryService = new DiagramQueryService(repository);
    }

    @Test
    void getDiagramByIdEnforcesViewPermissions() {
        Diagram diagram = new Diagram(DIAGRAM_ID, "Orders", DiagramType.ERD, DiagramData.EMPTY, 1,
                false, OWNER_ID, OWNER_ID, null, null);
        when(repository.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagram));

        assertThatThrownBy(() -> queryService.getDiagramById(DIAGRAM_ID, Caller.anonymous()))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> queryService.getDiagramById(DIAGRAM_ID, Caller.user(UUID.randomUUID())))
                .isInstanceOf(ForbiddenException.class);

        assertThat(queryService.getDiagramById(DIAGRAM_ID, Caller.user(OWNER_ID))).isSameAs(diagram);
        assertThat(queryService.getDiagramById(DIAGRAM_ID, Caller.shareToken(DIAGRAM_ID, ShareRole.VIEW)))
                .isSameAs(diagram);
    }

    @Test
    void offsetAndCursorQueriesNormalizeTitleAndDelegateToQueryRepository() {
        DiagramPage ownerPage = new DiagramPage(List.of(), 0);
        DiagramPage publicPage = new DiagramPage(List.of(), 0);
        DiagramCursor cursor = new DiagramCursor(Instant.parse("2026-12-13T00:00:00Z"), DIAGRAM_ID);
        DiagramCursorPage ownerCursorPage = new DiagramCursorPage(List.of(), false, null);
        DiagramCursorPage publicCursorPage = new DiagramCursorPage(List.of(), false, null);

        when(repository.findByOwnerId(OWNER_ID, DiagramType.UML, "CQRS", 0, 20)).thenReturn(ownerPage);
        when(repository.findPublicDiagrams(1, 10)).thenReturn(publicPage);
        when(repository.findByOwnerIdCursor(OWNER_ID, DiagramType.ERD, "Order", cursor, 15))
                .thenReturn(ownerCursorPage);
        when(repository.findPublicDiagramsCursor(cursor, 25)).thenReturn(publicCursorPage);

        assertThat(queryService.getDiagramsByOwner(
                new OwnerDiagramsQuery(OWNER_ID, DiagramType.UML, "  CQRS  ", 0, 20))).isSameAs(ownerPage);
        assertThat(queryService.getPublicDiagrams(new PublicDiagramsQuery(1, 10))).isSameAs(publicPage);
        assertThat(queryService.getDiagramsByOwnerCursor(
                new OwnerDiagramsCursorQuery(OWNER_ID, DiagramType.ERD, "  Order ", cursor, 15)))
                .isSameAs(ownerCursorPage);
        assertThat(queryService.getPublicDiagramsCursor(new PublicDiagramsCursorQuery(cursor, 25)))
                .isSameAs(publicCursorPage);

        verify(repository).findByOwnerId(OWNER_ID, DiagramType.UML, "CQRS", 0, 20);
        verify(repository).findPublicDiagrams(1, 10);
        verify(repository).findByOwnerIdCursor(OWNER_ID, DiagramType.ERD, "Order", cursor, 15);
        verify(repository).findPublicDiagramsCursor(cursor, 25);
    }

    @Test
    void validatesPaginationBoundsAndNullQueries() {
        assertThatThrownBy(() -> queryService.getDiagramsByOwner(
                new OwnerDiagramsQuery(OWNER_ID, null, null, -1, 10)))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.getPublicDiagrams(
                new PublicDiagramsQuery(0, DiagramQueryService.MAX_PAGE_SIZE + 1)))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.getDiagramsByOwnerCursor(
                new OwnerDiagramsCursorQuery(OWNER_ID, null, null, null, 0)))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.getPublicDiagramsCursor(
                new PublicDiagramsCursorQuery(null, DiagramQueryService.MAX_PAGE_SIZE + 1)))
                .isInstanceOf(InvalidInputException.class);

        assertThatThrownBy(() -> queryService.getDiagramsByOwner(null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.getPublicDiagrams(null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.getDiagramsByOwnerCursor(null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> queryService.getPublicDiagramsCursor(null))
                .isInstanceOf(InvalidInputException.class);
    }
}
