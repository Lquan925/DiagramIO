package com.diagramio.domain.share;

import com.diagramio.domain.exception.InvalidInputException;
import java.util.Locale;

/** Bộ lọc trạng thái thời hạn cho danh sách liên kết chia sẻ. */
public enum ShareStatusFilter {
    ALL("all"),
    ACTIVE("active"),
    EXPIRED("expired");

    private final String value;

    ShareStatusFilter(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static ShareStatusFilter from(String raw) {
        if (raw == null || raw.isBlank()) {
            return ALL;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (ShareStatusFilter filter : values()) {
            if (filter.value.equals(normalized)) {
                return filter;
            }
        }
        throw new InvalidInputException("status must be one of: all, active, expired");
    }
}
