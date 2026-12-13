package com.diagramio.domain.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.NotFoundException;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class DiagramVersionCommandServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T09:00:00Z");
    private static final DiagramData CURRENT_DATA = DiagramData.fromStorage("{\"nodes\":[{\"id\":\"cur\"}],\"edges\":[]}");
    private static final DiagramData OLD_DATA = DiagramData.fromStorage("{\"nodes\":[{\"id\":\"old\"}],\"edges\":[]}");

    private final DiagramCommandRepository diagramRepository = mock(DiagramCommandRepository.class);
    private final DiagramVersionCommandRepository versionRepository = mock(DiagramVersionCommandRepository.class);
    private final TransactionRunner inlineTransaction = java.util.function.Supplier::get;
    private final DiagramVersionCommandService commandService = new DiagramVersionCommandService(
            diagramRepository, versionRepository, inlineTransaction, Clock.fixed(NOW, ZoneOffset.UTC));

    private final UUID ownerId = UUID.randomUUID();
    private final UUID diagramId = UUID.randomUUID();
    private Diagram diagram;

    @BeforeEach
    void setUp() {
        diagram = new Diagram(diagramId, "Shop ERD", DiagramType.ERD, CURRENT_DATA, 5, false, ownerId, ownerId,
                NOW.minusSeconds(3600), NOW.minusSeconds(60));
        when(diagramRepository.findById(diagramId)).thenReturn(Optional.of(diagram));
        when(versionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(diagramRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void createVersionCommandLocksDiagramAndPersistsImmutableSnapshot() {
        when(versionRepository.maxVersionNumber(diagramId)).thenReturn(3);

        DiagramVersion created = commandService.createVersion(
                new CreateVersionCommand(diagramId, "Snapshot v4", 5, Caller.user(ownerId)));

        InOrder order = inOrder(versionRepository, diagramRepository);
        order.verify(versionRepository).lockDiagram(diagramId);
        order.verify(diagramRepository).findById(diagramId);
        order.verify(versionRepository).save(created);

        assertThat(created.versionNumber()).isEqualTo(4);
        assertThat(created.data()).isEqualTo(CURRENT_DATA);
        assertThat(created.note()).isEqualTo("Snapshot v4");
        assertThat(created.createdAt()).isEqualTo(NOW);
    }

    @Test
    void restoreCommandCreatesBackupAndUpdatesDiagramAtomically() {
        UUID targetId = UUID.randomUUID();
        when(versionRepository.findByIdAndDiagramId(targetId, diagramId))
                .thenReturn(Optional.of(new DiagramVersion(targetId, diagramId, 2, OLD_DATA, "v2", ownerId,
                        NOW.minusSeconds(600))));
        when(versionRepository.maxVersionNumber(diagramId)).thenReturn(7);

        RestoreResult result = commandService.restore(
                new RestoreVersionCommand(diagramId, targetId, 5, Caller.user(ownerId)));

        InOrder order = inOrder(versionRepository, diagramRepository);
        ArgumentCaptor<DiagramVersion> backupCaptor = ArgumentCaptor.forClass(DiagramVersion.class);
        order.verify(versionRepository).lockDiagram(diagramId);
        order.verify(diagramRepository).findById(diagramId);
        order.verify(versionRepository).save(backupCaptor.capture());
        order.verify(diagramRepository).save(diagram);

        assertThat(backupCaptor.getValue().versionNumber()).isEqualTo(8);
        assertThat(backupCaptor.getValue().data()).isEqualTo(CURRENT_DATA);
        assertThat(result.diagram().getData()).isEqualTo(OLD_DATA);
        assertThat(result.backup()).isEqualTo(backupCaptor.getValue());
    }

    @Test
    void rejectsStaleExpectedVersionPermissionDeniedMissingTargetAndNullCommands() {
        assertThatThrownBy(() -> commandService.createVersion((CreateVersionCommand) null))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> commandService.restore((RestoreVersionCommand) null))
                .isInstanceOf(InvalidInputException.class);

        assertThatThrownBy(() -> commandService.createVersion(
                new CreateVersionCommand(diagramId, "stale", 4, Caller.user(ownerId))))
                .isInstanceOf(OptimisticLockConflictException.class);
        assertThatThrownBy(() -> commandService.restore(
                new RestoreVersionCommand(diagramId, UUID.randomUUID(), 5,
                        Caller.shareToken(diagramId, ShareRole.VIEW))))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> commandService.restore(
                new RestoreVersionCommand(diagramId, UUID.randomUUID(), 5, Caller.user(ownerId))))
                .isInstanceOf(NotFoundException.class);

        verify(versionRepository, never()).save(any());
        verify(diagramRepository, never()).save(any());
    }
}
