package com.diagramio.api.version.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.io.IOException;

public record RestoreVersionRequest(
        @NotNull @PositiveOrZero
        @JsonDeserialize(using = StrictIntegerDeserializer.class)
        @Schema(description = "Version hiện tại của sơ đồ từ GET diagram, không phải số snapshot; lệch thì 409",
                example = "5", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
        Integer expectedVersion) {

    /** Reject Jackson's default string/decimal coercion for this required integer contract. */
    public static final class StrictIntegerDeserializer extends JsonDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return (Integer) context.handleUnexpectedToken(Integer.class, parser);
            }
            return parser.getIntValue();
        }
    }
}
