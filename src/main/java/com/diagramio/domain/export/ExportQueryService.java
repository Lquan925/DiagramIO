package com.diagramio.domain.export;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.Permission;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.exception.NotFoundException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/** Truy vấn kết quả export job kèm cấp Valet Key tải trực tiếp khi job đã hoàn tất. */
public class ExportQueryService {

    private final ExportJobRepository exportJobRepository;
    private final DiagramAccess diagramAccess;
    private final DiagramObjectStorage objectStorage;
    private final Clock clock;
    private final Duration presignTtl;

    public ExportQueryService(ExportJobRepository exportJobRepository,
                              DiagramAccess diagramAccess,
                              DiagramObjectStorage objectStorage,
                              Clock clock,
                              Duration presignTtl) {
        this.exportJobRepository = Objects.requireNonNull(exportJobRepository, "exportJobRepository");
        this.diagramAccess = Objects.requireNonNull(diagramAccess, "diagramAccess");
        this.objectStorage = Objects.requireNonNull(objectStorage, "objectStorage");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.presignTtl = Objects.requireNonNull(presignTtl, "presignTtl");
        if (presignTtl.isZero() || presignTtl.isNegative()) {
            throw new IllegalArgumentException("presignTtl must be positive");
        }
    }

    public ExportJobResult getExportJob(UUID jobId, Caller caller) {
        if (jobId == null) {
            throw new NotFoundException("Export job not found");
        }
        ExportJob job = exportJobRepository.findById(jobId)
                .orElseThrow(() -> new NotFoundException("Export job not found: " + jobId));
        // Kiểm tra lại quyền xem sơ đồ hiện tại (tránh cấp link nếu sơ đồ đã xóa, chuyển private hoặc token hết hạn).
        Diagram diagram = diagramAccess.require(job.diagramId(), caller, Permission.VIEW);
        if (job.status() != ExportJobStatus.COMPLETED) {
            return new ExportJobResult(job, null, null);
        }
        String filename = DiagramDownloadService.sanitizeFilename(diagram.getTitle(), diagram.getId())
                + "-" + job.jobId() + "." + job.format().fileExtension();
        PresignedDownload presigned = objectStorage.presignGet(job.artifact(), filename, presignTtl);
        long expiresInSeconds = Math.max(0L, Duration.between(clock.instant(), presigned.expiresAt()).getSeconds());
        return new ExportJobResult(job, presigned, expiresInSeconds);
    }
}
