package com.diagramio.domain.export;

import java.util.UUID;

/** Port lưu artifact theo jobId; ghi lặp lại cùng jobId phải ánh xạ về cùng logical artifact. */
@FunctionalInterface
public interface ExportStorage {

    ExportArtifact store(UUID jobId, ExportContent content);
}
