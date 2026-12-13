package com.diagramio.infrastructure.export;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Cấu hình kết nối MinIO/S3 và giới hạn thời gian sống Valet Key (Pre-signed URL). */
@ConfigurationProperties(prefix = "storage.minio")
public record MinioStorageProperties(
        boolean enabled,
        String endpoint,
        String publicEndpoint,
        String region,
        String accessKey,
        String secretKey,
        String bucket,
        Duration presignTtl,
        Duration connectTimeout,
        Duration readTimeout,
        Duration writeTimeout) {

    public static final Duration MAX_PRESIGN_TTL = Duration.ofSeconds(300);

    public MinioStorageProperties {
        Objects.requireNonNull(presignTtl, "storage.minio.presign-ttl is required");
        if (presignTtl.isZero() || presignTtl.isNegative() || presignTtl.compareTo(MAX_PRESIGN_TTL) > 0) {
            throw new IllegalArgumentException("storage.minio.presign-ttl must be between 1s and 300s");
        }
        requirePositive(connectTimeout, "storage.minio.connect-timeout");
        requirePositive(readTimeout, "storage.minio.read-timeout");
        requirePositive(writeTimeout, "storage.minio.write-timeout");
        if (enabled) {
            requireText(endpoint, "storage.minio.endpoint");
            requireText(region, "storage.minio.region");
            requireText(accessKey, "storage.minio.access-key");
            requireText(secretKey, "storage.minio.secret-key");
            requireText(bucket, "storage.minio.bucket");
        }
    }

    public String effectivePublicEndpoint() {
        return publicEndpoint != null && !publicEndpoint.isBlank() ? publicEndpoint.trim() : endpoint.trim();
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name + " is required");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank when MinIO storage is enabled");
        }
    }
}
