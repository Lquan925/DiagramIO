package com.diagramio.infrastructure.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.exception.StorageUnavailableException;
import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportContent;
import com.diagramio.domain.export.ExportLease;
import io.minio.BucketExistsArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import io.minio.messages.ErrorResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MinioExportStorageAdapterTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");

    private MinioClient internalClient;
    private MinioClient presignClient;
    private MinioStorageProperties properties;
    private MinioExportStorageAdapter adapter;

    @BeforeEach
    void setUp() {
        internalClient = mock(MinioClient.class);
        presignClient = mock(MinioClient.class);
        properties = new MinioStorageProperties(
                true,
                "http://minio:9000",
                "http://127.0.0.1:9000",
                "us-east-1",
                "minioadmin",
                "minioadmin",
                "diagramio-exports",
                Duration.ofSeconds(60),
                Duration.ofSeconds(2),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10));
        adapter = new MinioExportStorageAdapter(internalClient, presignClient, properties,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void createsBucketOnceAndStoresAttemptScopedArtifactsIdempotently() throws Exception {
        UUID jobId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        ExportLease attempt1 = new ExportLease(UUID.randomUUID(), 1);
        ExportLease attempt2 = new ExportLease(UUID.randomUUID(), 2);
        ExportContent content = new ExportContent("{\"ok\":true}".getBytes(StandardCharsets.UTF_8), "application/json");
        ErrorResponse missing = mock(ErrorResponse.class);
        when(missing.code()).thenReturn("NoSuchKey");
        ErrorResponseException notFoundEx = mock(ErrorResponseException.class);
        when(notFoundEx.errorResponse()).thenReturn(missing);

        StatObjectResponse existingStat = mock(StatObjectResponse.class);
        when(existingStat.contentType()).thenReturn("application/json");
        when(existingStat.size()).thenReturn((long) content.bytes().length);

        when(internalClient.bucketExists(any(BucketExistsArgs.class))).thenReturn(false);
        when(internalClient.statObject(any(StatObjectArgs.class)))
                .thenThrow(notFoundEx)
                .thenReturn(existingStat)
                .thenThrow(notFoundEx);

        ExportArtifact first = adapter.store(jobId, attempt1, content);
        ExportArtifact retrySameAttempt = adapter.store(jobId, attempt1, content);
        ExportArtifact nextAttempt = adapter.store(jobId, attempt2, content);

        assertThat(first.objectKey()).isEqualTo("exports/" + jobId + "/1/result.json");
        assertThat(retrySameAttempt).isEqualTo(first);
        assertThat(nextAttempt.objectKey()).isEqualTo("exports/" + jobId + "/2/result.json");
        assertThat(nextAttempt.objectKey()).isNotEqualTo(first.objectKey());
        verify(internalClient, times(1)).makeBucket(any(MakeBucketArgs.class));
        verify(internalClient, times(2)).putObject(any(PutObjectArgs.class));
    }

    @Test
    void presignsGetOnlyWithPublicEndpointAndCappedTtl() throws Exception {
        ExportArtifact artifact = new ExportArtifact("diagrams/d1/v2.svg", "image/svg+xml", 42L);
        when(presignClient.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenReturn("http://127.0.0.1:9000/diagramio-exports/diagrams/d1/v2.svg?X-Amz-Algorithm=AWS4-HMAC-SHA256");

        var download = adapter.presignGet(artifact, "my\"diagram.svg", Duration.ofSeconds(60));

        assertThat(download.url()).startsWith("http://127.0.0.1:9000/");
        assertThat(download.expiresAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(download.contentType()).isEqualTo("image/svg+xml");
        assertThat(download.sizeBytes()).isEqualTo(42L);

        ArgumentCaptor<GetPresignedObjectUrlArgs> captor = ArgumentCaptor.forClass(GetPresignedObjectUrlArgs.class);
        verify(presignClient).getPresignedObjectUrl(captor.capture());
        verify(internalClient, never()).getPresignedObjectUrl(any());
        GetPresignedObjectUrlArgs args = captor.getValue();
        assertThat(args.method()).isEqualTo(Method.GET);
        assertThat(args.expiry()).isEqualTo(60);
        assertThat(args.extraQueryParams().get("response-content-type")).containsExactly("image/svg+xml");
        assertThat(args.extraQueryParams().get("response-content-disposition"))
                .containsExactly("attachment; filename=\"mydiagram.svg\"");
    }

    @Test
    void translatesSdkFailuresWithoutLeakingInternalDetails() throws Exception {
        when(internalClient.statObject(any(StatObjectArgs.class)))
                .thenThrow(new IOException("Connection refused to http://minio:9000"));

        assertThatThrownBy(() -> adapter.findArtifact("diagrams/x/v1.json"))
                .isInstanceOf(StorageUnavailableException.class)
                .hasMessage("Object storage is temporarily unavailable")
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("minio:9000"));

        when(internalClient.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        assertThat(adapter.isHealthy()).isTrue();

        when(internalClient.bucketExists(any(BucketExistsArgs.class))).thenThrow(new IOException("down"));
        assertThat(adapter.isHealthy()).isFalse();
    }

    @Test
    void findArtifactTreatsNoSuchBucketAsEmptyOptional() throws Exception {
        ErrorResponse noBucket = mock(ErrorResponse.class);
        when(noBucket.code()).thenReturn("NoSuchBucket");
        ErrorResponseException ex = mock(ErrorResponseException.class);
        when(ex.errorResponse()).thenReturn(noBucket);
        when(internalClient.statObject(any(StatObjectArgs.class))).thenThrow(ex);

        assertThat(adapter.findArtifact("diagrams/d1/v1.json")).isEqualTo(Optional.empty());
    }

    @Test
    void disabledAdapterThrowsStorageUnavailable() {
        DisabledExportStorageAdapter disabled = new DisabledExportStorageAdapter();
        ExportContent content = new ExportContent("{}".getBytes(StandardCharsets.UTF_8), "application/json");
        ExportArtifact artifact = new ExportArtifact("k", "application/json", 2);

        assertThatThrownBy(() -> disabled.findArtifact("k")).isInstanceOf(StorageUnavailableException.class);
        assertThatThrownBy(() -> disabled.store(UUID.randomUUID(), new ExportLease(UUID.randomUUID(), 1), content))
                .isInstanceOf(StorageUnavailableException.class);
        assertThatThrownBy(() -> disabled.storeIfAbsent("k", content)).isInstanceOf(StorageUnavailableException.class);
        assertThatThrownBy(() -> disabled.presignGet(artifact, "a.json", Duration.ofSeconds(60)))
                .isInstanceOf(StorageUnavailableException.class);
    }
}
