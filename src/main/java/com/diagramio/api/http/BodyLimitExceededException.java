package com.diagramio.api.http;

import java.io.IOException;

public final class BodyLimitExceededException extends IOException {
    public static final String MESSAGE = "Request body exceeds the configured HTTP limit";

    public BodyLimitExceededException() {
        super(MESSAGE);
    }

    public static boolean causedBy(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof BodyLimitExceededException) return true;
            if (current.getCause() == current) break;
        }
        return false;
    }
}
