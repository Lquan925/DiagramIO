package com.diagramio.infrastructure.export;

import com.diagramio.domain.exception.StorageUnavailableException;
import com.diagramio.domain.export.DiagramObjectStorage;
import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportContent;
import com.diagramio.domain.export.ExportLease;
import com.diagramio.domain.export.ExportStorage;
import com.diagramio.domain.export.PresignedDownload;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.minio.BucketExistsArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Adapter Anti-Corruption Layer bọc MinIO SDK cho lưu trữ artifact và cấp Valet Key qua Pre-signed URL GET.
 * Không để kiểu dữ liệu hoặc ngoại lệ của MinIO hay OkHttp lọt ra tầng domain và API.
 */
public class MinioExportStorageAdapter implements ExportStorage, DiagramObjectStorage {

    private static final Logger log = LoggerFactory.getLogger(MinioExportStorageAdapter.class);

    private final MinioClient client;
    private final MinioClient presignClient;
    private final MinioStorageProperties properties;
    private final Clock clock;
    private volatile boolean bucketReady;

    public MinioExportStorageAdapter(MinioStorageProperties properties, Clock clock) {
        this(buildClient(properties.endpoint(), properties),
                buildClient(properties.effectivePublicEndpoint(), properties),
                properties, clock);
    }

    MinioExportStorageAdapter(MinioClient client,
                              MinioClient presignClient,
                              MinioStorageProperties properties,
                              Clock clock) {
        this.client = Objects.requireNonNull(client, "client");
        this.presignClient = Objects.requireNonNull(presignClient, "presignClient");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    private static MinioClient buildClient(String endpoint, MinioStorageProperties properties) {
        OkHttpClient httpClient = new OkHttpClient.Builder()
                .connectTimeout(properties.connectTimeout())
                .readTimeout(properties.readTimeout())
                .writeTimeout(properties.writeTimeout())
                .build();
        return MinioClient.builder()
                .endpoint(endpoint)
                .region(properties.region())
                .credentials(properties.accessKey(), properties.secretKey())
                .httpClient(httpClient)
                .build();
    }

    @Override
    @CircuitBreaker(name = "minioStorage")
    @Retry(name = "minioStorage")
    public ExportArtifact store(UUID jobId, ExportLease owner, ExportContent content) {
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(content, "content");
        String ext = extensionFor(content.contentType());
        return storeIfAbsentInternal("exports/" + jobId + "/" + owner.attempt() + "/result." + ext, content);
    }

    @Override
    @CircuitBreaker(name = "minioStorage")
    @Retry(name = "minioStorage")
    public Optional<ExportArtifact> findArtifact(String objectKey) {
        Objects.requireNonNull(objectKey, "objectKey");
        return findArtifactInternal(objectKey);
    }

    @Override
    @CircuitBreaker(name = "minioStorage")
    @Retry(name = "minioStorage")
    public ExportArtifact storeIfAbsent(String objectKey, ExportContent content) {
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(content, "content");
        return storeIfAbsentInternal(objectKey, content);
    }

    @Override
    @CircuitBreaker(name = "minioStorage")
    @Retry(name = "minioStorage")
    public PresignedDownload presignGet(ExportArtifact artifact, String downloadFilename, Duration ttl) {
        Objects.requireNonNull(artifact, "artifact");
        Objects.requireNonNull(ttl, "ttl");
        int expirySeconds = (int) Math.max(1L, Math.min(ttl.toSeconds(), MinioStorageProperties.MAX_PRESIGN_TTL.toSeconds()));
        String safeFilename = (downloadFilename == null || downloadFilename.isBlank())
                ? "diagram." + extensionFor(artifact.contentType())
                : downloadFilename.replace("\"", "").replace("\r", "").replace("\n", "");
        try {
            String url = presignClient.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(properties.bucket())
                    .object(artifact.objectKey())
                    .expiry(expirySeconds, TimeUnit.SECONDS)
                    .extraQueryParams(Map.of(
                            "response-content-type", artifact.contentType(),
                            "response-content-disposition", "attachment; filename=\"" + safeFilename + "\""))
                    .build());
            return new PresignedDownload(url, clock.instant().plusSeconds(expirySeconds),
                    artifact.contentType(), artifact.sizeBytes());
        } catch (Exception ex) {
            log.warn("MinIO failed on getPresignedObjectUrl: {}", ex.getClass().getSimpleName());
            throw new StorageUnavailableException("Object storage is temporarily unavailable");
        }
    }

    public boolean isHealthy() {
        try {
            client.bucketExists(BucketExistsArgs.builder().bucket(properties.bucket()).build());
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private Optional<ExportArtifact> findArtifactInternal(String objectKey) {
        try {
            StatObjectResponse stat = client.statObject(StatObjectArgs.builder()
                    .bucket(properties.bucket())
                    .object(objectKey)
                    .build());
            String contentType = stat.contentType() != null && !stat.contentType().isBlank()
                    ? stat.contentType()
                    : "application/octet-stream";
            return Optional.of(new ExportArtifact(objectKey, contentType, stat.size()));
        } catch (ErrorResponseException ex) {
            String code = ex.errorResponse() == null ? "" : ex.errorResponse().code();
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code) || "NoSuchBucket".equals(code)) {
                return Optional.empty();
            }
            log.warn("MinIO error on statObject: code={}", code);
            throw new StorageUnavailableException("Object storage is temporarily unavailable");
        } catch (Exception ex) {
            log.warn("MinIO unreachable on statObject: {}", ex.getClass().getSimpleName());
            throw new StorageUnavailableException("Object storage is temporarily unavailable");
        }
    }

    private ExportArtifact storeIfAbsentInternal(String objectKey, ExportContent content) {
        ensureBucket();
        Optional<ExportArtifact> existing = findArtifactInternal(objectKey);
        if (existing.isPresent()) {
            return existing.get();
        }
        byte[] bytes = content.bytes();
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(properties.bucket())
                    .object(objectKey)
                    .stream(new ByteArrayInputStream(bytes), bytes.length, -1)
                    .contentType(content.contentType())
                    .build());
            return new ExportArtifact(objectKey, content.contentType(), bytes.length);
        } catch (Exception ex) {
            log.warn("MinIO failed on putObject: {}", ex.getClass().getSimpleName());
            throw new StorageUnavailableException("Object storage is temporarily unavailable");
        }
    }

    private void ensureBucket() {
        if (bucketReady) {
            return;
        }
        synchronized (this) {
            if (bucketReady) {
                return;
            }
            try {
                boolean exists = client.bucketExists(BucketExistsArgs.builder()
                        .bucket(properties.bucket())
                        .build());
                if (!exists) {
                    client.makeBucket(MakeBucketArgs.builder()
                            .bucket(properties.bucket())
                            .build());
                }
                bucketReady = true;
            } catch (Exception ex) {
                log.warn("MinIO failed on ensureBucket: {}", ex.getClass().getSimpleName());
                throw new StorageUnavailableException("Object storage is temporarily unavailable");
            }
        }
    }

    private static String extensionFor(String contentType) {
        if ("application/json".equalsIgnoreCase(contentType)) {
            return "json";
        }
        if ("image/svg+xml".equalsIgnoreCase(contentType)) {
            return "svg";
        }
        if ("image/png".equalsIgnoreCase(contentType)) {
            return "png";
        }
        return "bin";
    }
}
