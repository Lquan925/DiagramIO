package com.diagramio.domain.diagram;

import com.diagramio.domain.exception.InvalidInputException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;

/**
 * Con trỏ phân trang keyset cho danh sách sơ đồ theo thứ tự.
 * Mã hóa dạng Base64URL để truyền qua tham số URL an toàn.
 */
public record DiagramCursor(Instant updatedAt, UUID id) {

    private static final int MAX_ENCODED_LENGTH = 256;

    public DiagramCursor {
        if (id == null) {
            throw new InvalidInputException("Invalid cursor");
        }
    }

    public static DiagramCursor from(DiagramSummary summary) {
        if (summary == null) {
            throw new InvalidInputException("Invalid cursor");
        }
        return new DiagramCursor(summary.updatedAt(), summary.id());
    }

    public String encode() {
        String raw = (updatedAt == null ? "" : updatedAt.toString()) + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Giải mã token con trỏ; trả về null nếu chuỗi truyền vào null hoặc rỗng. */
    public static DiagramCursor decodeOptional(String rawCursor) {
        if (rawCursor == null || rawCursor.isBlank()) {
            return null;
        }
        return decode(rawCursor);
    }

    public static DiagramCursor decode(String rawCursor) {
        if (rawCursor == null || rawCursor.isBlank() || rawCursor.length() > MAX_ENCODED_LENGTH) {
            throw new InvalidInputException("Invalid cursor");
        }
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(rawCursor.trim()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new InvalidInputException("Invalid cursor");
        }
        String[] parts = decoded.split("\\|", -1);
        if (parts.length != 2) {
            throw new InvalidInputException("Invalid cursor");
        }
        try {
            Instant updatedAt = parts[0].isEmpty() ? null : Instant.parse(parts[0]);
            UUID id = UUID.fromString(parts[1]);
            DiagramCursor cursor = new DiagramCursor(updatedAt, id);
            // Từ chối token thừa padding/ký tự lạ so với dạng chuẩn
            if (!cursor.encode().equals(rawCursor.trim())) {
                throw new InvalidInputException("Invalid cursor");
            }
            return cursor;
        } catch (IllegalArgumentException | DateTimeParseException ex) {
            throw new InvalidInputException("Invalid cursor");
        }
    }
}
