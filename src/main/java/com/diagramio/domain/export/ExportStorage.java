package com.diagramio.domain.export;

import java.util.UUID;

/**
 * Port lưu artifact bất biến theo job và attempt ({@code exports/{jobId}/{attempt}/result.<ext>}).
 * Thử lại cùng {@link ExportLease#attempt()} phải idempotent; các attempt khác nhau không ghi đè nhau.
 */
@FunctionalInterface
public interface ExportStorage {

    ExportArtifact store(UUID jobId, ExportLease owner, ExportContent content);
}
