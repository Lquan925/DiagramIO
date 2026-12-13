package com.diagramio.infrastructure.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.domain.auth.PasswordHasher;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import com.diagramio.infrastructure.security.SampleAccountSecurityManager;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=none",
        "management.health.db.enabled=false",
        "resilience4j.bulkhead.instances.bcrypt.max-concurrent-calls=1",
        "resilience4j.bulkhead.instances.bcrypt.max-wait-duration=0ms",
        "resilience4j.bulkhead.instances.diagramWrite.max-concurrent-calls=1",
        "resilience4j.bulkhead.instances.diagramWrite.max-wait-duration=0ms"
})
@AutoConfigureMockMvc
@Import(MockPostgresTestConfig.class)
class ResilienceBulkheadTest {

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private DiagramRepository diagramRepository;

    @Autowired
    private DiagramCommandRepository diagramCommandRepository;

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
    void diagramWriteBulkheadRejectsWhenAllPermitsAreOccupied() {
        Bulkhead bulkhead = bulkheadRegistry.bulkhead("diagramWrite");
        assertThat(bulkhead.tryAcquirePermission()).isTrue();
        try {
            Diagram diagram = new Diagram(UUID.randomUUID(), "Test", DiagramType.UML, DiagramData.EMPTY,
                    1, false, UUID.randomUUID(), null, Instant.now(), Instant.now());
            assertThatThrownBy(() -> diagramRepository.save(diagram))
                    .isInstanceOf(BulkheadFullException.class);
            assertThatThrownBy(() -> diagramCommandRepository.save(diagram))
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
        assertThat(bulkheadRegistry.bulkhead("diagramWrite")).isNotNull();
        assertThat(circuitBreakerRegistry.circuitBreaker("readReplica")).isNotNull();
        assertThat(circuitBreakerRegistry.circuitBreaker("redisCache")).isNotNull();
        assertThat(circuitBreakerRegistry.circuitBreaker("minioStorage")).isNotNull();

        mockMvc.perform(get("/actuator/prometheus")
                        .header("X-Monitoring-Token", "monitoring-secret-token-32chars-ok"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("resilience4j_bulkhead_available_concurrent_calls")))
                .andExpect(content().string(containsString("resilience4j_bulkhead_max_allowed_concurrent_calls")))
                .andExpect(content().string(containsString("resilience4j_circuitbreaker_state")));
    }
}
