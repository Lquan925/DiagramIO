package com.diagramio.domain.export;

import java.util.Objects;

/** Nội dung đã render, sao chép mảng byte để giữ tính bất biến. */
public record ExportContent(byte[] bytes, String contentType) {
    public ExportContent {
        bytes = Objects.requireNonNull(bytes, "bytes").clone();
        Objects.requireNonNull(contentType, "contentType");
        if (contentType.isBlank()) {
            throw new IllegalArgumentException("contentType must not be blank");
        }
    }

    @Override
    public byte[] bytes() {
        return bytes.clone();
    }
}
