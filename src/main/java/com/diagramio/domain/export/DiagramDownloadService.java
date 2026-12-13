package com.diagramio.domain.export;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.Permission;
import com.diagramio.domain.diagram.Diagram;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/** Cấp Valet Key (Pre-signed URL ngắn hạn, chỉ GET) để tải sơ đồ trực tiếp từ object storage. */
public class DiagramDownloadService {

    private final DiagramAccess diagramAccess;
    private final ExportRenderer renderer;
    private final DiagramObjectStorage objectStorage;
    private final Clock clock;
    private final Duration presignTtl;

    public DiagramDownloadService(DiagramAccess diagramAccess,
                                  ExportRenderer renderer,
                                  DiagramObjectStorage objectStorage,
                                  Clock clock,
                                  Duration presignTtl) {
        this.diagramAccess = Objects.requireNonNull(diagramAccess, "diagramAccess");
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.objectStorage = Objects.requireNonNull(objectStorage, "objectStorage");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.presignTtl = Objects.requireNonNull(presignTtl, "presignTtl");
        if (presignTtl.isZero() || presignTtl.isNegative()) {
            throw new IllegalArgumentException("presignTtl must be positive");
        }
    }

    public DiagramDownloadUrl issueDownloadUrl(UUID diagramId, ExportFormat format, Caller caller) {
        Objects.requireNonNull(format, "format");
        Diagram diagram = diagramAccess.require(diagramId, caller, Permission.VIEW);
        int version = diagram.getVersion() == null ? 0 : diagram.getVersion();
        String objectKey = "diagrams/" + diagram.getId() + "/v" + version + "." + format.fileExtension();
        ExportArtifact artifact = objectStorage.findArtifact(objectKey)
                .orElseGet(() -> {
                    ExportSnapshot snapshot = new ExportSnapshot(
                            UUID.randomUUID(),
                            diagram.getId(),
                            version,
                            diagram.getTitle() == null ? "" : diagram.getTitle(),
                            diagram.getData(),
                            clock.instant());
                    ExportContent content = renderer.render(snapshot, format);
                    return objectStorage.storeIfAbsent(objectKey, content);
                });
        String filename = sanitizeFilename(diagram.getTitle(), diagram.getId())
                + "-v" + version + "." + format.fileExtension();
        PresignedDownload presigned = objectStorage.presignGet(artifact, filename, presignTtl);
        long expiresInSeconds = Math.max(0L, Duration.between(clock.instant(), presigned.expiresAt()).getSeconds());
        return new DiagramDownloadUrl(
                diagram.getId(),
                version,
                format,
                presigned.url(),
                presigned.expiresAt(),
                expiresInSeconds,
                presigned.contentType(),
                presigned.sizeBytes());
    }

    static String sanitizeFilename(String title, UUID fallbackId) {
        if (title != null && !title.isBlank()) {
            String sanitized = title.trim()
                    .replaceAll("[^A-Za-z0-9._-]+", "-")
                    .replaceAll("^-+|-+$", "");
            if (!sanitized.isEmpty()) {
                return sanitized.length() > 64 ? sanitized.substring(0, 64) : sanitized;
            }
        }
        return "diagram-" + fallbackId;
    }
}
