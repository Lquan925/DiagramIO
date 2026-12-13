package com.diagramio.domain.export;

import java.util.Objects;

/** Opaque internal object reference, not a public or presigned URL. No vendor SDK types. */
public record ExportArtifact(String objectKey, String contentType, long sizeBytes) {
    public ExportArtifact {
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(contentType, "contentType");
        if (objectKey.isBlank() || contentType.isBlank() || sizeBytes < 0) {
            throw new IllegalArgumentException("artifact requires key, content type and nonnegative size");
        }
        if (objectKey.contains("://") || objectKey.contains("?")) {
            throw new IllegalArgumentException("objectKey must not be a URL");
        }
    }
}
