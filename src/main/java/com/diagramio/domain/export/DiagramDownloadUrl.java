package com.diagramio.domain.export;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Kết quả cấp Valet Key tải trực tiếp sơ đồ từ object storage. */
public record DiagramDownloadUrl(UUID diagramId, int version, ExportFormat format, String downloadUrl,
                                 Instant expiresAt, long expiresInSeconds, String contentType, long sizeBytes) {

    public DiagramDownloadUrl {
        Objects.requireNonNull(diagramId, "diagramId");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(downloadUrl, "downloadUrl");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(contentType, "contentType");
        if (version < 0 || expiresInSeconds < 0 || sizeBytes < 0) {
            throw new IllegalArgumentException("numeric fields must be nonnegative");
        }
    }
}
