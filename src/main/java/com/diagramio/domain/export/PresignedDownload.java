package com.diagramio.domain.export;

import java.time.Instant;
import java.util.Objects;

/** URL tải trực tiếp ngắn hạn (Valet Key) do adapter object storage cấp, không rò rỉ thông tin nội bộ. */
public record PresignedDownload(String url, Instant expiresAt, String contentType, long sizeBytes) {

    public PresignedDownload {
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(contentType, "contentType");
        if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            throw new IllegalArgumentException("presigned url must be http or https");
        }
        if (contentType.isBlank() || sizeBytes < 0) {
            throw new IllegalArgumentException("presigned download requires contentType and nonnegative size");
        }
    }
}
