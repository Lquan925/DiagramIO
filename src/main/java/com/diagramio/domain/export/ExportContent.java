package com.diagramio.domain.export;

import java.util.Objects;

/** Small-file proposal; future streaming support must be agreed before large formats are enabled. */
public record ExportContent(byte[] bytes, String contentType) {
    public ExportContent {
        bytes = Objects.requireNonNull(bytes, "bytes").clone();
        Objects.requireNonNull(contentType, "contentType");
        if (contentType.isBlank()) throw new IllegalArgumentException("contentType must not be blank");
    }

    @Override
    public byte[] bytes() { return bytes.clone(); }
}
