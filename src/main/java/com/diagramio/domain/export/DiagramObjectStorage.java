package com.diagramio.domain.export;

import java.time.Duration;
import java.util.Optional;

/**
 * Port Anti-Corruption Layer cho object storage + Valet Key (Pre-signed URL GET).
 * Cô lập hoàn toàn SDK lưu trữ (MinIO/S3) khỏi tầng nghiệp vụ.
 */
public interface DiagramObjectStorage {

    Optional<ExportArtifact> findArtifact(String objectKey);

    ExportArtifact storeIfAbsent(String objectKey, ExportContent content);

    PresignedDownload presignGet(ExportArtifact artifact, String downloadFilename, Duration ttl);
}
