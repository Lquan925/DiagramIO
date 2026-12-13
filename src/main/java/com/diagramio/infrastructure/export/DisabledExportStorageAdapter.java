package com.diagramio.infrastructure.export;

import com.diagramio.domain.exception.StorageUnavailableException;
import com.diagramio.domain.export.DiagramObjectStorage;
import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportContent;
import com.diagramio.domain.export.ExportLease;
import com.diagramio.domain.export.ExportStorage;
import com.diagramio.domain.export.PresignedDownload;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** Adapter thay thế khi tắt MinIO (`storage.minio.enabled=false`) để các bean khác vẫn khởi tạo an toàn. */
public class DisabledExportStorageAdapter implements ExportStorage, DiagramObjectStorage {

    @Override
    public ExportArtifact store(UUID jobId, ExportLease owner, ExportContent content) {
        throw new StorageUnavailableException("Object storage is disabled");
    }

    @Override
    public Optional<ExportArtifact> findArtifact(String objectKey) {
        throw new StorageUnavailableException("Object storage is disabled");
    }

    @Override
    public ExportArtifact storeIfAbsent(String objectKey, ExportContent content) {
        throw new StorageUnavailableException("Object storage is disabled");
    }

    @Override
    public PresignedDownload presignGet(ExportArtifact artifact, String downloadFilename, Duration ttl) {
        throw new StorageUnavailableException("Object storage is disabled");
    }
}
