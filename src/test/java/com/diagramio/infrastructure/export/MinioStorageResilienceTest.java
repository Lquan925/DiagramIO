package com.diagramio.infrastructure.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.domain.DatabaseHealth;
import com.diagramio.domain.DependencyHealthCheck;
import com.diagramio.domain.exception.StorageUnavailableException;
import com.diagramio.domain.export.DiagramObjectStorage;
import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportContent;
import com.diagramio.domain.export.PresignedDownload;
import com.diagramio.infrastructure.resilience.MockPostgresTestConfig;
import com.diagramio.infrastructure.security.SampleAccountSecurityManager;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.minio.BucketExistsArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=none",
        "management.health.db.enabled=false",
        "storage.minio.enabled=true",
        "health.cache-ttl=0s",
        "resilience4j.retry.configs.minio.wait-duration=10ms",
        "resilience4j.circuitbreaker.configs.default.sliding-window-size=4",
        "resilience4j.circuitbreaker.configs.default.minimum-number-of-calls=4",
        "resilience4j.circuitbreaker.configs.default.failure-rate-threshold=50",
        "resilience4j.circuitbreaker.configs.default.wait-duration-in-open-state=30s",
        "resilience4j.circuitbreaker.configs.default.permitted-number-of-calls-in-half-open-state=2",
        "resilience4j.circuitbreaker.configs.default.automatic-transition-from-open-to-half-open-enabled=false"
})
@AutoConfigureMockMvc
@Import({MockPostgresTestConfig.class, MinioStorageResilienceTest.MinioMockConfig.class})
class MinioStorageResilienceTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");

    @TestConfiguration
    static class MinioMockConfig {

        @Bean
        MinioClient mockInternalMinioClient() {
            return mock(MinioClient.class);
        }

        @Bean
        MinioClient mockPresignMinioClient() {
            return mock(MinioClient.class);
        }

        @Bean
        @Primary
        MinioExportStorageAdapter testMinioExportStorageAdapter(
                MinioClient mockInternalMinioClient,
                MinioClient mockPresignMinioClient,
                MinioStorageProperties properties) {
            return new MinioExportStorageAdapter(
                    mockInternalMinioClient,
                    mockPresignMinioClient,
                    properties,
                    Clock.fixed(NOW, ZoneOffset.UTC));
        }
    }

    @Autowired
    private DiagramObjectStorage storage;

    @Autowired
    private MinioClient mockInternalMinioClient;

    @Autowired
    private MinioClient mockPresignMinioClient;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private List<DependencyHealthCheck> dependencyHealthChecks;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private Flyway flyway;

    @MockitoBean
    private SampleAccountSecurityManager sampleAccountSecurityManager;

    @MockitoBean
    private DatabaseHealth databaseHealth;

    @BeforeEach
    void resetMocksAndCircuitBreaker() {
        circuitBreakerRegistry.circuitBreaker("minioStorage").reset();
        clearInvocations(mockInternalMinioClient, mockPresignMinioClient);
    }

    @Test
    void findArtifactRetriesTransientStorageUnavailableExceptionAndSucceedsOnThirdAttempt() throws Exception {
        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.contentType()).thenReturn("application/json");
        when(stat.size()).thenReturn(24L);

        when(mockInternalMinioClient.statObject(any(StatObjectArgs.class)))
                .thenThrow(new IOException("Connection reset 1"))
                .thenThrow(new IOException("Connection reset 2"))
                .thenReturn(stat);

        var found = storage.findArtifact("exports/job-1/1/result.json");
        assertThat(found).isPresent();
        assertThat(found.get().sizeBytes()).isEqualTo(24L);
        verify(mockInternalMinioClient, times(3)).statObject(any(StatObjectArgs.class));
    }

    @Test
    void findArtifactDoesNotRetryNotFoundErrorFromMinio() throws Exception {
        ErrorResponseException noSuchKey = errorResponse("NoSuchKey");
        when(mockInternalMinioClient.statObject(any(StatObjectArgs.class))).thenThrow(noSuchKey);

        assertThat(storage.findArtifact("exports/missing/1/result.json")).isEmpty();
        verify(mockInternalMinioClient, times(1)).statObject(any(StatObjectArgs.class));
        assertThat(circuitBreakerRegistry.circuitBreaker("minioStorage").getMetrics().getNumberOfFailedCalls())
                .isZero();
    }

    @Test
    void storeIfAbsentAndPresignRetryTransientErrors() throws Exception {
        ErrorResponseException noSuchKey = errorResponse("NoSuchKey");
        when(mockInternalMinioClient.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        when(mockInternalMinioClient.statObject(any(StatObjectArgs.class))).thenThrow(noSuchKey);
        when(mockInternalMinioClient.putObject(any(PutObjectArgs.class)))
                .thenThrow(new IOException("Put timeout"))
                .thenReturn(null);
        when(mockPresignMinioClient.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenThrow(new IOException("Presign hiccup"))
                .thenReturn("http://127.0.0.1:9000/diagramio-exports/exports/j/1/result.json?X-Amz-Signature=ok");

        ExportArtifact stored = storage.storeIfAbsent(
                "exports/j/1/result.json",
                new ExportContent("{\"nodes\":[]}".getBytes(StandardCharsets.UTF_8), "application/json"));
        PresignedDownload presigned = storage.presignGet(stored, "diagram.json", Duration.ofSeconds(30));

        assertThat(stored.objectKey()).isEqualTo("exports/j/1/result.json");
        assertThat(presigned.url()).contains("X-Amz-Signature=ok");
        verify(mockInternalMinioClient, times(2)).putObject(any(PutObjectArgs.class));
        verify(mockPresignMinioClient, times(2)).getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class));
    }

    @Test
    void minioCircuitBreakerOpensHaltsRetriesFailsFastAndRecovers() throws Exception {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("minioStorage");
        when(mockInternalMinioClient.statObject(any(StatObjectArgs.class)))
                .thenThrow(new IOException("MinIO down"));

        // First client call runs 3 attempts under Retry and leaves 3 failed calls in the CB window
        assertThatThrownBy(() -> storage.findArtifact("exports/outage/1/result.json"))
                .isInstanceOf(StorageUnavailableException.class);
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);

        // Second client call hits min-calls=4 on attempt 1, opens CB, and Retry ignores CallNotPermittedException
        assertThatThrownBy(() -> storage.findArtifact("exports/outage/2/result.json"))
                .isInstanceOf(CallNotPermittedException.class);
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        verify(mockInternalMinioClient, times(4)).statObject(any(StatObjectArgs.class));

        clearInvocations(mockInternalMinioClient, mockPresignMinioClient);
        ExportArtifact sample = new ExportArtifact("exports/fast-fail/1/result.json", "application/json", 12L);
        assertThatThrownBy(() -> storage.findArtifact("exports/fast-fail/1/result.json"))
                .isInstanceOf(CallNotPermittedException.class);
        assertThatThrownBy(() -> storage.presignGet(sample, "diagram.json", Duration.ofSeconds(30)))
                .isInstanceOf(CallNotPermittedException.class);
        verifyNoInteractions(mockInternalMinioClient, mockPresignMinioClient);

        cb.transitionToHalfOpenState();
        when(mockPresignMinioClient.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenReturn("http://127.0.0.1:9000/diagramio-exports/exports/fast-fail/1/result.json");
        storage.presignGet(sample, "diagram.json", Duration.ofSeconds(30));
        storage.presignGet(sample, "diagram.json", Duration.ofSeconds(30));
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void minioHealthCheckIsRegisteredNonCriticalAndExposedOnHealthEndpoint() throws Exception {
        assertThat(dependencyHealthChecks)
                .anySatisfy(check -> {
                    assertThat(check.name()).isEqualTo("minio");
                    assertThat(check.critical()).isFalse();
                });

        when(databaseHealth.isUp()).thenReturn(true);
        when(mockInternalMinioClient.bucketExists(any(BucketExistsArgs.class)))
                .thenReturn(true)
                .thenThrow(new IOException("MinIO unreachable"));

        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.minio").value("UP"));

        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.minio").value("DOWN"));
    }

    private static ErrorResponseException errorResponse(String code) {
        ErrorResponse error = mock(ErrorResponse.class);
        when(error.code()).thenReturn(code);
        ErrorResponseException ex = mock(ErrorResponseException.class);
        when(ex.errorResponse()).thenReturn(error);
        return ex;
    }
}
