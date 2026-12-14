package com.diagramio.api.export;

import com.diagramio.domain.export.ExportJob;
import com.diagramio.domain.export.ExportJobResult;
import com.diagramio.domain.export.PresignedDownload;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

@Schema(description = "Trạng thái export job và Valet Key tải kết quả khi job đã hoàn tất")
public record ExportJobResponse(
        UUID jobId,
        UUID diagramId,
        String format,
        String status,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        String downloadUrl,
        Instant expiresAt,
        Long expiresInSeconds,
        String contentType,
        Long sizeBytes,
        String failureCode) {

    public static ExportJobResponse fromDomain(ExportJobResult result) {
        ExportJob job = result.job();
        PresignedDownload download = result.download();
        return new ExportJobResponse(
                job.jobId(),
                job.diagramId(),
                job.format().name().toLowerCase(Locale.ROOT),
                job.status().name(),
                job.createdAt(),
                job.startedAt(),
                job.finishedAt(),
                download == null ? null : download.url(),
                download == null ? null : download.expiresAt(),
                result.expiresInSeconds(),
                download == null ? null : download.contentType(),
                download == null ? null : download.sizeBytes(),
                job.failure() == null ? null : job.failure().name());
    }
}
