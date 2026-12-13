package com.diagramio.infrastructure.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.diagramio.config.ReadCacheConfig;
import com.diagramio.domain.DependencyHealthCheck;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.infrastructure.cache.ReadCacheProperties;
import com.diagramio.infrastructure.cache.RedisCacheBackplane;
import com.diagramio.infrastructure.datasource.DataSourceContextHolder;
import com.diagramio.infrastructure.datasource.DataSourceRoutingConfig;
import com.diagramio.infrastructure.datasource.DataSourceType;
import com.diagramio.infrastructure.datasource.ReplicationRoutingDataSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ReadReplicaAndRedisCircuitBreakerTest {

    @AfterEach
    void cleanupTransactionState() {
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setActualTransactionActive(false);
        DataSourceContextHolder.clear();
    }

    @Test
    void replicaCircuitBreakerFallsBackToPrimaryOpensShortCircuitsAndRecovers() throws SQLException {
        DataSource primaryDs = mock(DataSource.class);
        DataSource replicaDs = mock(DataSource.class);
        Connection primaryConn = mock(Connection.class);
        Connection primaryAuthConn = mock(Connection.class);
        Connection replicaConn = mock(Connection.class);

        when(primaryDs.getConnection()).thenReturn(primaryConn);
        when(primaryDs.getConnection("user", "pass")).thenReturn(primaryAuthConn);

        CircuitBreaker cb = CircuitBreaker.of("readReplica", testCircuitBreakerConfig());
        ReplicationRoutingDataSource routing = new ReplicationRoutingDataSource(true, primaryDs, replicaDs, cb);
        routing.setTargetDataSources(Map.of(DataSourceType.PRIMARY, primaryDs, DataSourceType.REPLICA, replicaDs));
        routing.setDefaultTargetDataSource(primaryDs);
        routing.afterPropertiesSet();

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);

        when(replicaDs.getConnection()).thenReturn(replicaConn);
        assertThat(routing.getConnection()).isSameAs(replicaConn);
        verify(primaryDs, never()).getConnection();

        when(replicaDs.getConnection()).thenThrow(new SQLException("Replica connection refused"));
        for (int i = 0; i < 4; i++) {
            assertThat(routing.getConnection()).isSameAs(primaryConn);
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        clearInvocations(replicaDs, primaryDs);
        assertThat(routing.getConnection()).isSameAs(primaryConn);
        assertThat(routing.getConnection("user", "pass")).isSameAs(primaryAuthConn);
        verifyNoInteractions(replicaDs);

        DataSourceContextHolder.runOnPrimary(() -> {
            try {
                assertThat(routing.getConnection()).isSameAs(primaryConn);
            } catch (SQLException ex) {
                throw new AssertionError(ex);
            }
        });
        verifyNoInteractions(replicaDs);

        cb.transitionToHalfOpenState();
        doReturn(replicaConn).when(replicaDs).getConnection();
        assertThat(routing.getConnection()).isSameAs(replicaConn);
        assertThat(routing.getConnection()).isSameAs(replicaConn);
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void readReplicaHealthCheckReportsStatusWithoutFailingOverallReadiness() throws SQLException {
        DataSource replicaDs = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        when(replicaDs.getConnection()).thenReturn(conn).thenThrow(new SQLException("Replica down"));
        when(conn.isValid(1)).thenReturn(true);

        DependencyHealthCheck check = new DataSourceRoutingConfig().readReplicaHealthCheck(replicaDs);
        assertThat(check.name()).isEqualTo("readReplica");
        assertThat(check.critical()).isFalse();
        assertThat(check.isUp()).isTrue();
        assertThat(check.isUp()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisCircuitBreakerFailsOpenShortCircuitsWhileOpenAndRecovers() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        ReadCacheProperties properties = new ReadCacheProperties(
                ReadCacheProperties.Mode.REDIS,
                1024 * 1024,
                Duration.ofSeconds(30),
                1000,
                Duration.ofSeconds(30));
        CircuitBreaker cb = CircuitBreaker.of("redisCache", testCircuitBreakerConfig());
        RedisCacheBackplane backplane = new RedisCacheBackplane(redis, objectMapper, properties, cb);

        UUID diagramId = UUID.randomUUID();
        Diagram sample = new Diagram(diagramId, "Cached", DiagramType.UML, DiagramData.EMPTY,
                1, false, UUID.randomUUID(), null, Instant.now(), Instant.now());

        // Invalid JSON deserialization must fail open without tripping the Redis circuit breaker
        when(values.get(any())).thenReturn("{not-valid-json");
        assertThat(backplane.getDiagram(diagramId)).isEmpty();
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);

        when(values.get(any())).thenThrow(new RedisConnectionFailureException("Redis unreachable"));
        for (int i = 0; i < 4; i++) {
            assertThat(backplane.getDiagram(diagramId)).isEmpty();
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        long fallbacksAtOpen = backplane.stats().fallbacks();

        clearInvocations(redis, values);
        assertThat(backplane.getDiagram(diagramId)).isEmpty();
        backplane.putDiagram(diagramId, sample, Duration.ofSeconds(30));
        backplane.evictDiagram(diagramId);
        backplane.getShare("hash", "raw");
        backplane.evictShare("hash");
        backplane.onDiagramChanged(diagramId);
        backplane.onDiagramDeleted(diagramId);
        backplane.onShareChanged("hash");
        backplane.onShareChangedById(UUID.randomUUID());
        backplane.onSharesChanged();

        verifyNoInteractions(redis, values);
        assertThat(backplane.stats().fallbacks()).isGreaterThan(fallbacksAtOpen);
        assertThat(cb.getMetrics().getNumberOfNotPermittedCalls()).isGreaterThanOrEqualTo(10L);

        cb.transitionToHalfOpenState();
        doReturn(null).when(values).get(any());
        assertThat(backplane.getDiagram(diagramId)).isEmpty();
        assertThat(backplane.getDiagram(diagramId)).isEmpty();
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(values, times(2)).get(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisHealthCheckIsNonCriticalAndReflectsPing() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        ReadCacheProperties properties = new ReadCacheProperties(
                ReadCacheProperties.Mode.REDIS,
                1024 * 1024,
                Duration.ofSeconds(30),
                1000,
                Duration.ofSeconds(30));
        RedisCacheBackplane backplane = new RedisCacheBackplane(redis, objectMapper, properties);

        when(redis.execute(any(RedisCallback.class)))
                .thenReturn("PONG")
                .thenThrow(new RedisConnectionFailureException("Redis down"));

        DependencyHealthCheck check = new ReadCacheConfig().redisHealthCheck(backplane);
        assertThat(check.name()).isEqualTo("redis");
        assertThat(check.critical()).isFalse();
        assertThat(check.isUp()).isTrue();
        assertThat(check.isUp()).isFalse();
    }

    private static CircuitBreakerConfig testCircuitBreakerConfig() {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(4)
                .minimumNumberOfCalls(4)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(2)
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .build();
    }
}
