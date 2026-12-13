package com.diagramio.domain.export;

import java.util.Objects;

/** Kết quả truy vấn export job kèm Valet Key tải file khi job đã COMPLETED. */
public record ExportJobResult(ExportJob job, PresignedDownload download, Long expiresInSeconds) {

    public ExportJobResult {
        Objects.requireNonNull(job, "job");
        if (job.status() == ExportJobStatus.COMPLETED) {
            if (download == null || expiresInSeconds == null || expiresInSeconds < 0) {
                throw new IllegalArgumentException("completed export result requires presigned download");
            }
        } else if (download != null || expiresInSeconds != null) {
            throw new IllegalArgumentException("non-completed export result must not include presigned download");
        }
    }
}
