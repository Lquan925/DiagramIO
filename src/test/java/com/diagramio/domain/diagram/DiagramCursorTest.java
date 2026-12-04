package com.diagramio.domain.diagram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.diagramio.domain.exception.InvalidInputException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DiagramCursorTest {

    private static final Instant TS = Instant.parse("2026-01-02T03:04:05.123456Z");
    private static final UUID ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Test
    void encodesAndDecodesRoundTripWithTimestamp() {
        DiagramCursor original = new DiagramCursor(TS, ID);
        String encoded = original.encode();

        DiagramCursor decoded = DiagramCursor.decode(encoded);

        assertThat(decoded).isEqualTo(original);
        assertThat(decoded.updatedAt()).isEqualTo(TS);
        assertThat(decoded.id()).isEqualTo(ID);
    }

    @Test
    void encodesAndDecodesRoundTripWithNullTimestamp() {
        DiagramCursor original = new DiagramCursor(null, ID);
        String encoded = original.encode();

        DiagramCursor decoded = DiagramCursor.decode(encoded);

        assertThat(decoded).isEqualTo(original);
        assertThat(decoded.updatedAt()).isNull();
        assertThat(decoded.id()).isEqualTo(ID);
    }

    @Test
    void decodeOptionalReturnsNullOnNullOrBlank() {
        assertThat(DiagramCursor.decodeOptional(null)).isNull();
        assertThat(DiagramCursor.decodeOptional("")).isNull();
        assertThat(DiagramCursor.decodeOptional("   ")).isNull();
    }

    @Test
    void decodeRejectsInvalidOrTamperedTokens() {
        assertThatThrownBy(() -> DiagramCursor.decode(null)).isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> DiagramCursor.decode(" ")).isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> DiagramCursor.decode("not-base64!!!")).isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> DiagramCursor.decode("a".repeat(257))).isInstanceOf(InvalidInputException.class);

        String missingSeparator = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(ID.toString().getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> DiagramCursor.decode(missingSeparator)).isInstanceOf(InvalidInputException.class);

        String badTimestamp = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("not-an-instant|" + ID).getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> DiagramCursor.decode(badTimestamp)).isInstanceOf(InvalidInputException.class);

        String badUuid = Base64.getUrlEncoder().withoutPadding()
                .encodeToString((TS + "|not-a-uuid").getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> DiagramCursor.decode(badUuid)).isInstanceOf(InvalidInputException.class);

        // Token có padding '=' không đúng chuẩn Base64URL withoutPadding phải bị từ chối
        String padded = Base64.getUrlEncoder()
                .encodeToString((TS + "|" + ID).getBytes(StandardCharsets.UTF_8));
        if (padded.contains("=")) {
            assertThatThrownBy(() -> DiagramCursor.decode(padded)).isInstanceOf(InvalidInputException.class);
        }
    }

    @Test
    void cursorPageFromWindowSetsHasNextAndNextCursorCorrectly() {
        DiagramSummary s1 = summary(UUID.fromString("00000000-0000-0000-0000-000000000003"), TS);
        DiagramSummary s2 = summary(UUID.fromString("00000000-0000-0000-0000-000000000002"), TS);
        DiagramSummary s3 = summary(UUID.fromString("00000000-0000-0000-0000-000000000001"), TS);

        // Lấy 3 phần tử cho trang kích thước 2 - hasNext = true, cắt còn 2 phần tử, nextCursor = s2
        DiagramCursorPage hasMore = DiagramCursorPage.fromWindow(List.of(s1, s2, s3), 2);
        assertThat(hasMore.content()).containsExactly(s1, s2);
        assertThat(hasMore.hasNext()).isTrue();
        assertThat(hasMore.nextCursor()).isEqualTo(DiagramCursor.from(s2));

        // Số phần tử đúng bằng size - hasNext = false, nextCursor = null
        DiagramCursorPage exact = DiagramCursorPage.fromWindow(List.of(s1, s2), 2);
        assertThat(exact.content()).containsExactly(s1, s2);
        assertThat(exact.hasNext()).isFalse();
        assertThat(exact.nextCursor()).isNull();

        // Danh sách rỗng - hasNext = false, nextCursor = null
        DiagramCursorPage empty = DiagramCursorPage.fromWindow(List.of(), 2);
        assertThat(empty.content()).isEmpty();
        assertThat(empty.hasNext()).isFalse();
        assertThat(empty.nextCursor()).isNull();
    }

    private static DiagramSummary summary(UUID id, Instant updatedAt) {
        return new DiagramSummary(id, "Diagram", DiagramType.UML, 1, false, ID, ID, updatedAt, updatedAt);
    }
}
