package com.diagramio.domain.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.exception.DiagramNotFoundException;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.UnauthorizedException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DiagramDownloadServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");
    private static final UUID OWNER_ID = UUID.randomUUID();
    private static final UUID OTHER_ID = UUID.randomUUID();
    private static final UUID DIAGRAM_ID = UUID.randomUUID();

    private DiagramRepository diagramRepository;
    private ExportRenderer renderer;
    private DiagramObjectStorage objectStorage;
    private DiagramDownloadService service;

    @BeforeEach
    void setUp() {
        diagramRepository = mock(DiagramRepository.class);
        renderer = mock(ExportRenderer.class);
        objectStorage = mock(DiagramObjectStorage.class);
        service = new DiagramDownloadService(
                new DiagramAccess(diagramRepository),
                renderer,
                objectStorage,
                Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofSeconds(60));
    }

    @Test
    void rendersStoresAndPresignsWhenArtifactIsMissing() {
        Diagram diagram = diagram(false, 3, "Order / ERD Diagram");
        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagram));
        String expectedKey = "diagrams/" + DIAGRAM_ID + "/v3.svg";
        ExportContent content = new ExportContent("<svg/>".getBytes(StandardCharsets.UTF_8), "image/svg+xml");
        ExportArtifact artifact = new ExportArtifact(expectedKey, "image/svg+xml", 6L);
        PresignedDownload presigned = new PresignedDownload(
                "https://minio.local/bucket/" + expectedKey + "?X-Amz-Signature=abc",
                NOW.plusSeconds(60), "image/svg+xml", 6L);

        when(objectStorage.findArtifact(expectedKey)).thenReturn(Optional.empty());
        when(renderer.render(any(ExportSnapshot.class), eq(ExportFormat.SVG))).thenReturn(content);
        when(objectStorage.storeIfAbsent(expectedKey, content)).thenReturn(artifact);
        when(objectStorage.presignGet(artifact, "Order-ERD-Diagram-v3.svg", Duration.ofSeconds(60)))
                .thenReturn(presigned);

        DiagramDownloadUrl result = service.issueDownloadUrl(DIAGRAM_ID, ExportFormat.SVG, Caller.user(OWNER_ID));

        assertThat(result.diagramId()).isEqualTo(DIAGRAM_ID);
        assertThat(result.version()).isEqualTo(3);
        assertThat(result.format()).isEqualTo(ExportFormat.SVG);
        assertThat(result.downloadUrl()).isEqualTo(presigned.url());
        assertThat(result.expiresAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(result.expiresInSeconds()).isEqualTo(60L);
        assertThat(result.contentType()).isEqualTo("image/svg+xml");
        assertThat(result.sizeBytes()).isEqualTo(6L);
    }

    @Test
    void reusesExistingVersionedArtifactWithoutReRendering() {
        Diagram diagram = diagram(true, 5, "Public Graph");
        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagram));
        String expectedKey = "diagrams/" + DIAGRAM_ID + "/v5.json";
        ExportArtifact existing = new ExportArtifact(expectedKey, "application/json", 128L);
        PresignedDownload presigned = new PresignedDownload(
                "http://localhost:9000/exports/" + expectedKey + "?sig=1",
                NOW.plusSeconds(60), "application/json", 128L);

        when(objectStorage.findArtifact(expectedKey)).thenReturn(Optional.of(existing));
        when(objectStorage.presignGet(existing, "Public-Graph-v5.json", Duration.ofSeconds(60))).thenReturn(presigned);

        DiagramDownloadUrl result = service.issueDownloadUrl(DIAGRAM_ID, ExportFormat.JSON, Caller.anonymous());

        assertThat(result.downloadUrl()).isEqualTo(presigned.url());
        verifyNoInteractions(renderer);
        verify(objectStorage, never()).storeIfAbsent(any(), any());
    }

    @Test
    void enforcesDiagramAccessForAnonymousOtherAndMissingDiagram() {
        Diagram privateDiagram = diagram(false, 1, "Secret");
        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(privateDiagram));

        assertThatThrownBy(() -> service.issueDownloadUrl(DIAGRAM_ID, ExportFormat.JSON, Caller.anonymous()))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> service.issueDownloadUrl(DIAGRAM_ID, ExportFormat.JSON, Caller.user(OTHER_ID)))
                .isInstanceOf(ForbiddenException.class);

        UUID missingId = UUID.randomUUID();
        when(diagramRepository.findById(missingId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.issueDownloadUrl(missingId, ExportFormat.JSON, Caller.user(OWNER_ID)))
                .isInstanceOf(DiagramNotFoundException.class);

        verifyNoInteractions(renderer, objectStorage);
    }

    @Test
    void allowsValidShareTokenRegardlessOfViewOrEditRole() {
        Diagram privateDiagram = diagram(false, 2, "Shared");
        when(diagramRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(privateDiagram));
        ExportArtifact existing = new ExportArtifact("diagrams/" + DIAGRAM_ID + "/v2.png", "image/png", 64L);
        when(objectStorage.findArtifact(existing.objectKey())).thenReturn(Optional.of(existing));
        when(objectStorage.presignGet(eq(existing), any(), eq(Duration.ofSeconds(60))))
                .thenReturn(new PresignedDownload("http://minio/x", NOW.plusSeconds(60), "image/png", 64L));

        Caller shareViewer = Caller.shareToken(DIAGRAM_ID, com.diagramio.domain.access.ShareRole.VIEW);
        DiagramDownloadUrl url = service.issueDownloadUrl(DIAGRAM_ID, ExportFormat.PNG, shareViewer);
        assertThat(url.format()).isEqualTo(ExportFormat.PNG);
    }

    private static Diagram diagram(boolean isPublic, int version, String title) {
        return new Diagram(DIAGRAM_ID, title, DiagramType.UML, DiagramData.EMPTY,
                version, isPublic, OWNER_ID, OWNER_ID, NOW, NOW);
    }
}
