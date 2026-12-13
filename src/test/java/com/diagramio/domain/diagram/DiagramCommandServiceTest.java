package com.diagramio.domain.diagram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DiagramCommandServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T03:00:00Z");
    private static final UUID OWNER_ID = UUID.randomUUID();
    private static final UUID DIAGRAM_ID = UUID.randomUUID();

    private DiagramCommandRepository repository;
    private DiagramCommandService commandService;

    @BeforeEach
    void setUp() {
        repository = mock(DiagramCommandRepository.class);
        commandService = new DiagramCommandService(repository, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void createDiagramCommandInitializesDefaultDataPrivateVisibilityAndClockTimestamps() {
        when(repository.save(any(Diagram.class))).thenAnswer(inv -> inv.getArgument(0));

        Diagram created = commandService.createDiagram(
                new CreateDiagramCommand("Architecture CQRS", DiagramType.UML, OWNER_ID));

        assertThat(created.getTitle()).isEqualTo("Architecture CQRS");
        assertThat(created.getDiagramType()).isEqualTo(DiagramType.UML);
        assertThat(created.getOwnerId()).isEqualTo(OWNER_ID);
        assertThat(created.getData()).isEqualTo(DiagramData.EMPTY);
        assertThat(created.isPublic()).isFalse();
        assertThat(created.getVersion()).isEqualTo(1);
        assertThat(created.getCreatedAt()).isEqualTo(NOW);
        assertThat(created.getUpdatedAt()).isEqualTo(NOW);
        verify(repository).save(created);
    }

    @Test
    void updateDiagramCommandUpdatesFieldsAndEnforcesOwnerOnlyVisibilityChange() {
        Diagram existing = new Diagram(DIAGRAM_ID, "Old", DiagramType.ERD, DiagramData.EMPTY, 2,
                false, OWNER_ID, OWNER_ID, NOW.minusSeconds(60), NOW.minusSeconds(60));
        when(repository.findById(DIAGRAM_ID)).thenReturn(Optional.of(existing));
        when(repository.save(any(Diagram.class))).thenAnswer(inv -> inv.getArgument(0));
        DiagramData newData = DiagramData.of("{\"nodes\":[{\"id\":\"n1\"}],\"edges\":[]}");

        Diagram updatedByLink = commandService.updateDiagram(new UpdateDiagramCommand(
                DIAGRAM_ID, "Edited via Link", DiagramType.UML, newData, true,
                Caller.shareToken(DIAGRAM_ID, ShareRole.EDIT), 2));

        assertThat(updatedByLink.getTitle()).isEqualTo("Edited via Link");
        assertThat(updatedByLink.getDiagramType()).isEqualTo(DiagramType.UML);
        assertThat(updatedByLink.getData()).isEqualTo(newData);
        assertThat(updatedByLink.isPublic()).isFalse();
        assertThat(updatedByLink.getUpdatedBy()).isNull();
        assertThat(updatedByLink.getUpdatedAt()).isEqualTo(NOW);

        Diagram updatedByOwner = commandService.updateDiagram(new UpdateDiagramCommand(
                DIAGRAM_ID, "Published by Owner", DiagramType.UML, newData, true,
                Caller.user(OWNER_ID), 2));

        assertThat(updatedByOwner.isPublic()).isTrue();
        assertThat(updatedByOwner.getUpdatedBy()).isEqualTo(OWNER_ID);
    }

    @Test
    void updateDiagramCommandRejectsVersionMismatchWithoutSaving() {
        Diagram existing = new Diagram(DIAGRAM_ID, "Old", DiagramType.ERD, DiagramData.EMPTY, 4,
                false, OWNER_ID, OWNER_ID, NOW, NOW);
        when(repository.findById(DIAGRAM_ID)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> commandService.updateDiagram(new UpdateDiagramCommand(
                DIAGRAM_ID, "Stale", DiagramType.ERD, DiagramData.EMPTY, false,
                Caller.user(OWNER_ID), 3)))
                .isInstanceOf(OptimisticLockConflictException.class);

        verify(repository, never()).save(any());
    }

    @Test
    void deleteDiagramCommandAllowsOwnerAndRejectsEditor() {
        Diagram existing = new Diagram(DIAGRAM_ID, "Old", DiagramType.ERD, DiagramData.EMPTY, 1,
                false, OWNER_ID, OWNER_ID, NOW, NOW);
        when(repository.findById(DIAGRAM_ID)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> commandService.deleteDiagram(
                new DeleteDiagramCommand(DIAGRAM_ID, Caller.shareToken(DIAGRAM_ID, ShareRole.EDIT))))
                .isInstanceOf(ForbiddenException.class);
        verify(repository, never()).deleteById(any());

        commandService.deleteDiagram(new DeleteDiagramCommand(DIAGRAM_ID, Caller.user(OWNER_ID)));
        verify(repository).deleteById(DIAGRAM_ID);
    }

    @Test
    void rejectsNullCommands() {
        assertThatThrownBy(() -> commandService.createDiagram((CreateDiagramCommand) null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> commandService.updateDiagram(null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> commandService.deleteDiagram(null))
                .isInstanceOf(InvalidInputException.class);
    }
}
