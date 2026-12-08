package com.diagramio.infrastructure.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.domain.auth.PasswordHasher;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import com.diagramio.infrastructure.security.SampleAccountSecurityManager;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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
        "resilience4j.bulkhead.instances.bcrypt.max-concurrent-calls=1",
        "resilience4j.bulkhead.instances.bcrypt.max-wait-duration=0ms"
})
@AutoConfigureMockMvc
@Import(ResilienceBulkheadTest.TestConfig.class)
class ResilienceBulkheadTest {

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
    private PasswordHasher passwordHasher;

    @Autowired
    private BulkheadRegistry bulkheadRegistry;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private RetryRegistry retryRegistry;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private Flyway flyway;

    @MockitoBean
    private SampleAccountSecurityManager sampleAccountSecurityManager;

    @Test
    void bcryptBulkheadRejectsWhenAllPermitsAreOccupied() {
        Bulkhead bulkhead = bulkheadRegistry.bulkhead("bcrypt");
        assertThat(bulkhead.tryAcquirePermission()).isTrue();
        try {
            assertThatThrownBy(() -> passwordHasher.hash("secret-password"))
                    .isInstanceOf(BulkheadFullException.class);
        } finally {
            bulkhead.releasePermission();
        }
    }

    @Test
    void retryNeverRetriesOptimisticLockConflict() {
        Retry retry = retryRegistry.retry("idempotentRead");
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> Retry.decorateRunnable(retry, () -> {
            attempts.incrementAndGet();
            throw new OptimisticLockConflictException(UUID.randomUUID(), 1, 2);
        }).run()).isInstanceOf(OptimisticLockConflictException.class);

        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void resilienceMetricsAreExposedOnPrometheusEndpoint() throws Exception {
        // Trigger registry registration for configured instances
        assertThat(bulkheadRegistry.bulkhead("diagramWrite")).isNotNull();
        assertThat(circuitBreakerRegistry.circuitBreaker("readReplica")).isNotNull();
        assertThat(circuitBreakerRegistry.circuitBreaker("redisCache")).isNotNull();
        assertThat(circuitBreakerRegistry.circuitBreaker("minioStorage")).isNotNull();

        mockMvc.perform(get("/actuator/prometheus")
                        .header("X-Monitoring-Token", "monitoring-secret-token-32chars-ok"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("resilience4j_bulkhead_available_concurrent_calls")))
                .andExpect(content().string(containsString("resilience4j_circuitbreaker_state")));
    }
}
