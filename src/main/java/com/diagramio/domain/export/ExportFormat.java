package com.diagramio.domain.export;

import com.diagramio.domain.exception.InvalidInputException;
import java.util.Locale;

/** Định dạng xuất sơ đồ được hỗ trợ qua Anti-Corruption Layer. */
public enum ExportFormat {
    JSON("application/json", "json"),
    SVG("image/svg+xml", "svg"),
    PNG("image/png", "png");

    private final String contentType;
    private final String fileExtension;

    ExportFormat(String contentType, String fileExtension) {
        this.contentType = contentType;
        this.fileExtension = fileExtension;
    }

    public String contentType() {
        return contentType;
    }

    public String fileExtension() {
        return fileExtension;
    }

    public static ExportFormat from(String raw) {
        if (raw == null || raw.isBlank()) {
            return JSON;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (ExportFormat value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        throw new InvalidInputException("Unsupported export format: " + raw + " (supported: json, svg, png)");
    }
}
