package com.diagramio.domain.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.exception.DiagramNotFoundException;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.NotFoundException;
import com.diagramio.domain.exception.UnauthorizedException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ExportQueryServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");
    private static final UUID OWNER_ID = UUID.randomUUID();
    private static final UUID OTHER_ID = UUID.randomUUID();
    private static final UUID DIAGRAM_ID = UUID.randomUUID();
    private static final UUID JOB_ID = UUID.randomUUID();

    private ExportJobRepository jobRepository;
    private DiagramRepository diagramRepository;
    private DiagramObjectStorage objectStorage;
    private ExportQueryService service;

    @BeforeEach
    void setUp() {
        jobRepository = mock(ExportJobRepository.class);
        diagramRepository = mock(DiagramRepository.class);
        objectStorage = mock(DiagramObjectStorage.class);
        service = new ExportQueryService(
                jobRepository,
                new DiagramAccess(diagramRepository),
                objectStorage,
                Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofSeconds(60));
    }

    @Test
    void returnsPresignedDownloadWhenJobCompletedAndCallerAuthorized() {
        ExportArtifact artifact = new ExportArtifact("exports/" + JOB_ID + "/1/result.png", "image/png", 1024L);
        ExportJob claimed = ExportJob.pending(JOB_ID, DIAGRAM_ID, OWNER_ID, ExportFormat.PNG, UUID.randomUUID(), NOW)
                .claim(UUID.randomUUID(), NOW.plusSeconds(1), Duration.ofSeconds(30), 3);
        ExportJob completed = claimed.complete(claimed.activeLease(), artifact, NOW.plusSeconds(2));
        Diagram diagram = new Diagram(DIAGRAM_ID, "Checkout Flow", DiagramType.UML, DiagramData.EMPTY,
                1, false, OWNER_ID, OWNER_ID, NOW, NOW);
        PresignedDownload presigned = new PresignedDownload(
                "http://minio:9000/diagramio/exports/" + JOB_ID + ".png?X-Amz-Signature=xyz",
                NOW.plusSeconds(60), "image/png", 1024L);

        when(jobRepository.findById(JOB_ID)).thenReturn(Optional.of(completed));
        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagram));
        when(objectStorage.presignGet(artifact, "Checkout-Flow-" + JOB_ID + ".png", Duration.ofSeconds(60)))
                .thenReturn(presigned);

        ExportJobResult result = service.getExportJob(JOB_ID, Caller.shareToken(DIAGRAM_ID, ShareRole.VIEW));

        assertThat(result.job()).isEqualTo(completed);
        assertThat(result.download()).isEqualTo(presigned);
        assertThat(result.expiresInSeconds()).isEqualTo(60L);
    }

    @Test
    void omitsPresignedDownloadWhilePendingOrFailed() {
        ExportJob pending = ExportJob.pending(JOB_ID, DIAGRAM_ID, OWNER_ID, ExportFormat.JSON, UUID.randomUUID(), NOW);
        Diagram diagram = new Diagram(DIAGRAM_ID, "Flow", DiagramType.ERD, DiagramData.EMPTY,
                1, true, OWNER_ID, OWNER_ID, NOW, NOW);

        when(jobRepository.findById(JOB_ID)).thenReturn(Optional.of(pending));
        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagram));

        ExportJobResult pendingResult = service.getExportJob(JOB_ID, Caller.anonymous());
        assertThat(pendingResult.download()).isNull();
        assertThat(pendingResult.expiresInSeconds()).isNull();

        ExportJob active = pending.claim(UUID.randomUUID(), NOW, Duration.ofSeconds(30), 3);
        ExportJob failed = active.fail(active.activeLease(), ExportFailure.RENDER_FAILED, NOW);
        when(jobRepository.findById(JOB_ID)).thenReturn(Optional.of(failed));
        ExportJobResult failedResult = service.getExportJob(JOB_ID, Caller.anonymous());
        assertThat(failedResult.job().failure()).isEqualTo(ExportFailure.RENDER_FAILED);
        assertThat(failedResult.download()).isNull();

        verifyNoInteractions(objectStorage);
    }

    @Test
    void enforcesPermissionsAndReturnsNotFoundForDeletedDiagramOrMissingJob() {
        ExportJob active = ExportJob.pending(JOB_ID, DIAGRAM_ID, OWNER_ID, ExportFormat.JSON, UUID.randomUUID(), NOW)
                .claim(UUID.randomUUID(), NOW, Duration.ofSeconds(30), 3);
        ExportJob completed = active.complete(active.activeLease(),
                new ExportArtifact("exports/x/1/result.json", "application/json", 10), NOW);
        when(jobRepository.findById(JOB_ID)).thenReturn(Optional.of(completed));

        Diagram privateDiagram = new Diagram(DIAGRAM_ID, "Private", DiagramType.UML, DiagramData.EMPTY,
                1, false, OWNER_ID, OWNER_ID, NOW, NOW);
        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(privateDiagram));

        assertThatThrownBy(() -> service.getExportJob(JOB_ID, Caller.anonymous()))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> service.getExportJob(JOB_ID, Caller.user(OTHER_ID)))
                .isInstanceOf(ForbiddenException.class);

        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getExportJob(JOB_ID, Caller.user(OWNER_ID)))
                .isInstanceOf(DiagramNotFoundException.class);

        UUID unknownJob = UUID.randomUUID();
        when(jobRepository.findById(unknownJob)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getExportJob(unknownJob, Caller.user(OWNER_ID)))
                .isInstanceOf(NotFoundException.class);

        verifyNoInteractions(objectStorage);
    }
}
