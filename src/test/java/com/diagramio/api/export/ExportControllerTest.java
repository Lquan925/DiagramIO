package com.diagramio.api.export;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.api.GlobalExceptionHandler;
import com.diagramio.config.SecurityConfig;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.exception.DiagramNotFoundException;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.NotFoundException;
import com.diagramio.domain.exception.StorageUnavailableException;
import com.diagramio.domain.exception.UnauthorizedException;
import com.diagramio.domain.export.DiagramDownloadService;
import com.diagramio.domain.export.DiagramDownloadUrl;
import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportFailure;
import com.diagramio.domain.export.ExportFormat;
import com.diagramio.domain.export.ExportJob;
import com.diagramio.domain.export.ExportJobResult;
import com.diagramio.domain.export.ExportQueryService;
import com.diagramio.domain.export.PresignedDownload;
import com.diagramio.domain.share.ShareService;
import com.diagramio.infrastructure.security.JwtTokenProvider;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ExportController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class})
class ExportControllerTest {

    private static final UUID USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID DIAGRAM_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID JOB_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DiagramDownloadService downloadService;

    @MockitoBean
    private ExportQueryService exportQueryService;

    @MockitoBean
    private ShareService shareService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @Test
    void downloadUrlReturnsPresignedResponseForOwnerAndPublicDefaultingToJson() throws Exception {
        when(downloadService.issueDownloadUrl(DIAGRAM_ID, ExportFormat.JSON, Caller.user(USER_ID)))
                .thenReturn(new DiagramDownloadUrl(
                        DIAGRAM_ID, 2, ExportFormat.JSON,
                        "http://localhost:9000/diagramio-exports/diagrams/x/v2.json?sig=1",
                        NOW.plusSeconds(60), 60L, "application/json", 512L));

        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID)
                        .with(user(USER_ID.toString())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagramId").value(DIAGRAM_ID.toString()))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.format").value("json"))
                .andExpect(jsonPath("$.downloadUrl").value("http://localhost:9000/diagramio-exports/diagrams/x/v2.json?sig=1"))
                .andExpect(jsonPath("$.expiresInSeconds").value(60))
                .andExpect(jsonPath("$.contentType").value("application/json"))
                .andExpect(jsonPath("$.sizeBytes").value(512));
    }

    @Test
    void downloadUrlAllowsAnonymousPublicAndShareTokenCallers() throws Exception {
        when(downloadService.issueDownloadUrl(DIAGRAM_ID, ExportFormat.PNG, Caller.anonymous()))
                .thenReturn(new DiagramDownloadUrl(
                        DIAGRAM_ID, 1, ExportFormat.PNG,
                        "http://localhost:9000/diagramio-exports/diagrams/x/v1.png?sig=2",
                        NOW.plusSeconds(60), 60L, "image/png", 4096L));

        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID).param("format", "png"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.format").value("png"))
                .andExpect(jsonPath("$.contentType").value("image/png"));

        when(shareService.resolveShareToken("view-tok"))
                .thenReturn(Optional.of(Caller.shareToken(DIAGRAM_ID, ShareRole.VIEW)));
        when(downloadService.issueDownloadUrl(DIAGRAM_ID, ExportFormat.SVG,
                Caller.shareToken(DIAGRAM_ID, ShareRole.VIEW)))
                .thenReturn(new DiagramDownloadUrl(
                        DIAGRAM_ID, 1, ExportFormat.SVG,
                        "http://localhost:9000/diagramio-exports/diagrams/x/v1.svg?sig=3",
                        NOW.plusSeconds(60), 60L, "image/svg+xml", 800L));

        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID)
                        .param("format", "svg")
                        .header("X-Share-Token", "view-tok"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.format").value("svg"));
    }

    @Test
    void downloadUrlMapsInvalidFormatUnauthorizedForbiddenNotFoundAndStorageUnavailable() throws Exception {
        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID)
                        .param("format", "pdf")
                        .with(user(USER_ID.toString())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        when(downloadService.issueDownloadUrl(DIAGRAM_ID, ExportFormat.JSON, Caller.anonymous()))
                .thenThrow(new UnauthorizedException("Authentication required"));
        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID))
                .andExpect(status().isUnauthorized());

        when(downloadService.issueDownloadUrl(DIAGRAM_ID, ExportFormat.JSON, Caller.user(USER_ID)))
                .thenThrow(new ForbiddenException("No access"));
        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID).with(user(USER_ID.toString())))
                .andExpect(status().isForbidden());

        when(downloadService.issueDownloadUrl(DIAGRAM_ID, ExportFormat.SVG, Caller.user(USER_ID)))
                .thenThrow(new DiagramNotFoundException("Missing"));
        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID)
                        .param("format", "svg")
                        .with(user(USER_ID.toString())))
                .andExpect(status().isNotFound());

        when(downloadService.issueDownloadUrl(DIAGRAM_ID, ExportFormat.PNG, Caller.user(USER_ID)))
                .thenThrow(new StorageUnavailableException("Object storage is temporarily unavailable"));
        mockMvc.perform(get("/api/v1/diagrams/{id}/download-url", DIAGRAM_ID)
                        .param("format", "png")
                        .with(user(USER_ID.toString())))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503));
    }

    @Test
    void exportJobEndpointReturnsStatusWithoutLeakingObjectKey() throws Exception {
        ExportArtifact artifact = new ExportArtifact("exports/" + JOB_ID + "/1/result.png", "image/png", 2048L);
        ExportJob claimed = ExportJob.pending(JOB_ID, DIAGRAM_ID, USER_ID, ExportFormat.PNG, UUID.randomUUID(), NOW)
                .claim(UUID.randomUUID(), NOW.plusSeconds(1), java.time.Duration.ofSeconds(30), 3);
        ExportJob completed = claimed.complete(claimed.activeLease(), artifact, NOW.plusSeconds(2));
        PresignedDownload download = new PresignedDownload(
                "http://localhost:9000/diagramio-exports/exports/" + JOB_ID + ".png?sig=ok",
                NOW.plusSeconds(60), "image/png", 2048L);

        when(exportQueryService.getExportJob(JOB_ID, Caller.user(USER_ID)))
                .thenReturn(new ExportJobResult(completed, download, 60L));

        mockMvc.perform(get("/api/v1/exports/{jobId}", JOB_ID).with(user(USER_ID.toString())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(JOB_ID.toString()))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.downloadUrl").value(download.url()))
                .andExpect(jsonPath("$.expiresInSeconds").value(60))
                .andExpect(jsonPath("$.objectKey").doesNotExist())
                .andExpect(content().string(not(containsString("objectKey"))));
    }

    @Test
    void exportJobEndpointHandlesPendingFailedUnauthorizedForbiddenAndNotFound() throws Exception {
        ExportJob claimed = ExportJob.pending(JOB_ID, DIAGRAM_ID, USER_ID, ExportFormat.JSON, UUID.randomUUID(), NOW)
                .claim(UUID.randomUUID(), NOW.plusSeconds(1), java.time.Duration.ofSeconds(30), 3);
        ExportJob failed = claimed.fail(claimed.activeLease(), ExportFailure.RENDER_FAILED, NOW.plusSeconds(2));
        when(exportQueryService.getExportJob(eq(JOB_ID), any()))
                .thenReturn(new ExportJobResult(failed, null, null));

        mockMvc.perform(get("/api/v1/exports/{jobId}", JOB_ID).with(user(USER_ID.toString())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value("RENDER_FAILED"))
                .andExpect(jsonPath("$.downloadUrl").doesNotExist());

        when(exportQueryService.getExportJob(JOB_ID, Caller.anonymous()))
                .thenThrow(new UnauthorizedException("Authentication required"));
        mockMvc.perform(get("/api/v1/exports/{jobId}", JOB_ID))
                .andExpect(status().isUnauthorized());

        when(exportQueryService.getExportJob(JOB_ID, Caller.user(USER_ID)))
                .thenThrow(new NotFoundException("Missing"));
        mockMvc.perform(get("/api/v1/exports/{jobId}", JOB_ID).with(user(USER_ID.toString())))
                .andExpect(status().isNotFound());
    }
}
