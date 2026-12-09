package com.diagramio.infrastructure.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.infrastructure.diagram.DiagramEntity;
import com.diagramio.infrastructure.diagram.DiagramJpaRepository;
import com.diagramio.infrastructure.security.SampleAccountSecurityManager;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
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
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=none",
        "management.health.db.enabled=false",
        "resilience4j.retry.configs.idempotent.wait-duration=10ms",
        "resilience4j.circuitbreaker.configs.default.sliding-window-size=4",
        "resilience4j.circuitbreaker.configs.default.minimum-number-of-calls=4",
        "resilience4j.circuitbreaker.configs.default.failure-rate-threshold=50",
        "resilience4j.circuitbreaker.configs.default.wait-duration-in-open-state=150ms",
        "resilience4j.circuitbreaker.configs.default.permitted-number-of-calls-in-half-open-state=2",
        "resilience4j.circuitbreaker.configs.default.automatic-transition-from-open-to-half-open-enabled=false"
})
@AutoConfigureMockMvc
@Import(ResilienceCircuitBreakerAndRetryTest.TestConfig.class)
class ResilienceCircuitBreakerAndRetryTest {

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        public DataSource dataSource() throws SQLException {
            DataSource ds = mock(DataSource.class);
            Connection conn = mock(Connection.class);
            DatabaseMetaData meta = mock(DatabaseMetaData.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(meta);
            when(meta.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(meta.getDatabaseMajorVersion()).thenReturn(15);
            when(meta.getDatabaseMinorVersion()).thenReturn(0);
            return ds;
        }
    }

    @Autowired
    private DiagramRepository diagramRepository;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DiagramJpaRepository diagramJpaRepository;

    @MockitoBean
    private Flyway flyway;

    @MockitoBean
    private SampleAccountSecurityManager sampleAccountSecurityManager;

    @BeforeEach
    void resetCircuitBreakers() {
        circuitBreakerRegistry.circuitBreaker("readReplica").reset();
        circuitBreakerRegistry.circuitBreaker("minioStorage").reset();
    }

    @Test
    void readReplicaCircuitBreakerTransitionsClosedOpenHalfOpenClosedWithPrimaryFallback() throws InterruptedException {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("readReplica");
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);

        // 4 consecutive failures exceed 50% threshold -> transitions to OPEN
        for (int i = 0; i < 4; i++) {
            String result = executeWithFallback(cb, () -> {
                throw new DataAccessResourceFailureException("Replica unreachable");
            }, () -> "primary-fallback");
            assertThat(result).isEqualTo("primary-fallback");
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        // While OPEN, calls are short-circuited immediately to fallback
        String openResult = executeWithFallback(cb, () -> "replica-data", () -> "primary-fallback");
        assertThat(openResult).isEqualTo("primary-fallback");

        // After wait duration, next call probes in HALF_OPEN; 2 successes close the circuit
        Thread.sleep(200);
        String probe1 = executeWithFallback(cb, () -> "replica-recovered", () -> "primary-fallback");
        assertThat(probe1).isEqualTo("replica-recovered");
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);

        String probe2 = executeWithFallback(cb, () -> "replica-recovered", () -> "primary-fallback");
        assertThat(probe2).isEqualTo("replica-recovered");
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void minioCircuitBreakerFailsFastWithCallNotPermittedWhenOpen() {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("minioStorage");
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> cb.executeSupplier(() -> {
                throw new RuntimeException("MinIO timeout");
            })).isInstanceOf(RuntimeException.class);
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        assertThatThrownBy(() -> cb.executeSupplier(() -> "presigned-url"))
                .isInstanceOf(CallNotPermittedException.class);
    }

    @Test
    void idempotentReadRetriesTransientDatabaseFailureAndSucceedsOnThirdAttempt() {
        UUID id = UUID.randomUUID();
        DiagramEntity entity = new DiagramEntity();
        entity.setId(id);
        entity.setTitle("Recovered Diagram");
        entity.setDiagramType("UML");
        entity.setOwnerId(UUID.randomUUID());
        entity.setData("{\"nodes\":[],\"edges\":[]}");
        entity.setVersion(1);
        entity.setPublic(false);

        when(diagramJpaRepository.findById(id))
                .thenThrow(new DataAccessResourceFailureException("Transient drop 1"))
                .thenThrow(new DataAccessResourceFailureException("Transient drop 2"))
                .thenReturn(Optional.of(entity));

        Optional<Diagram> result = diagramRepository.findById(id);

        assertThat(result).isPresent();
        assertThat(result.get().getTitle()).isEqualTo("Recovered Diagram");
        verify(diagramJpaRepository, times(3)).findById(id);
    }

    @Test
    void idempotentReadDoesNotRetryNonTransientDomainException() {
        UUID id = UUID.randomUUID();
        when(diagramJpaRepository.findById(any())).thenThrow(new InvalidInputException("Bad input"));

        assertThatThrownBy(() -> diagramRepository.findById(id))
                .isInstanceOf(InvalidInputException.class);

        verify(diagramJpaRepository, times(1)).findById(id);
    }

    @Test
    void retryAndCircuitBreakerMetricsAreExportedToPrometheus() throws Exception {
        UUID id = UUID.randomUUID();
        when(diagramJpaRepository.findById(id)).thenReturn(Optional.empty());
        diagramRepository.findById(id);

        mockMvc.perform(get("/actuator/prometheus")
                        .header("X-Monitoring-Token", "monitoring-secret-token-32chars-ok"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("resilience4j_retry_calls_total")))
                .andExpect(content().string(containsString("resilience4j_circuitbreaker_state")));
    }

    private static <T> T executeWithFallback(CircuitBreaker cb, Supplier<T> primary, Supplier<T> fallback) {
        try {
            return cb.executeSupplier(primary);
        } catch (RuntimeException ex) {
            return fallback.get();
        }
    }
}
