package com.diagramio.domain.export;

import java.util.Objects;
import java.util.UUID;

/** Ownership proof: the attempt is a monotonic fence, even if a token is accidentally reused. */
public record ExportLease(UUID token, int attempt) {
    public ExportLease {
        Objects.requireNonNull(token, "token");
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be positive");
        }
    }
}
