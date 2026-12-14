package com.diagramio.infrastructure.datasource;

import com.diagramio.domain.DependencyHealthCheck;
import com.zaxxer.hikari.HikariDataSource;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.sql.Connection;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;

/**
 * Cấu hình cặp HikariDataSource cho PostgreSQL Primary và Read Replica,
 * bọc bằng {@link ReplicationRoutingDataSource} và {@link LazyConnectionDataSourceProxy}.
 *
 * <p>Chỉ kích hoạt khi {@code app.datasource.replica.enabled=true}. Khi tắt ở dev hoặc test,
 * Spring Boot giữ nguyên cấu hình DataSource đơn mặc định.
 *
 * <p>{@link LazyConnectionDataSourceProxy} là bắt buộc để Spring hoãn lấy JDBC connection cho tới
 * khi {@code @Transactional(readOnly = true)} đã được gắn lên {@code TransactionSynchronizationManager}.
 */
@Configuration
@EnableConfigurationProperties(DataSourceRoutingProperties.class)
@ConditionalOnProperty(name = "app.datasource.replica.enabled", havingValue = "true")
public class DataSourceRoutingConfig {

    @Bean(name = "primaryDataSource", destroyMethod = "close")
    @FlywayDataSource
    public HikariDataSource primaryDataSource(
            DataSourceProperties primaryProperties,
            ObjectProvider<JdbcConnectionDetails> connectionDetailsProvider,
            @Value("${spring.datasource.hikari.maximum-pool-size:5}") int maximumPoolSize,
            @Value("${spring.datasource.hikari.minimum-idle:1}") int minimumIdle) {
        JdbcConnectionDetails details = connectionDetailsProvider.getIfAvailable();
        String url = details != null ? details.getJdbcUrl() : primaryProperties.determineUrl();
        String username = details != null ? details.getUsername() : primaryProperties.determineUsername();
        String password = details != null ? details.getPassword() : primaryProperties.determinePassword();

        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("HikariPool-Primary");
        ds.setJdbcUrl(url);
        ds.setUsername(username);
        ds.setPassword(password);
        ds.setMaximumPoolSize(maximumPoolSize);
        ds.setMinimumIdle(minimumIdle);
        ds.setReadOnly(false);
        return ds;
    }

    @Bean(name = "replicaDataSource", destroyMethod = "close")
    public HikariDataSource replicaDataSource(
            DataSourceProperties primaryProperties,
            DataSourceRoutingProperties routingProperties) {
        DataSourceRoutingProperties.Replica replica = routingProperties.getReplica();
        if (replica.getUrl().isBlank()) {
            throw new IllegalStateException(
                    "app.datasource.replica.url (SPRING_DATASOURCE_REPLICA_URL) must be set when replica is enabled");
        }
        String username = replica.getUsername().isBlank() ? primaryProperties.determineUsername() : replica.getUsername();
        String password = replica.getPassword().isBlank() ? primaryProperties.determinePassword() : replica.getPassword();

        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("HikariPool-Replica");
        ds.setJdbcUrl(replica.getUrl());
        ds.setUsername(username);
        ds.setPassword(password);
        ds.setMaximumPoolSize(replica.getMaximumPoolSize());
        ds.setMinimumIdle(replica.getMinimumIdle());
        ds.setConnectionTimeout(replica.getConnectionTimeoutMs());
        ds.setReadOnly(true);
        return ds;
    }

    @Bean(name = "routingDataSource")
    public ReplicationRoutingDataSource routingDataSource(
            @Qualifier("primaryDataSource") DataSource primaryDataSource,
            @Qualifier("replicaDataSource") DataSource replicaDataSource,
            @Value("${app.cqrs.role:all}") String cqrsRole,
            ObjectProvider<CircuitBreakerRegistry> circuitBreakerRegistryProvider) {
        boolean allowReplica = !"command".equalsIgnoreCase(cqrsRole == null ? "" : cqrsRole.trim());
        ReplicationRoutingDataSource routing = new ReplicationRoutingDataSource(
                allowReplica,
                primaryDataSource,
                replicaDataSource,
                () -> {
                    CircuitBreakerRegistry registry = circuitBreakerRegistryProvider.getIfAvailable();
                    return registry == null ? null : registry.circuitBreaker("readReplica");
                });
        routing.setTargetDataSources(Map.of(
                DataSourceType.PRIMARY, primaryDataSource,
                DataSourceType.REPLICA, replicaDataSource));
        routing.setDefaultTargetDataSource(primaryDataSource);
        routing.afterPropertiesSet();
        return routing;
    }

    @Bean
    public DependencyHealthCheck readReplicaHealthCheck(
            @Qualifier("replicaDataSource") DataSource replicaDataSource) {
        return new DependencyHealthCheck() {
            @Override
            public String name() {
                return "readReplica";
            }

            @Override
            public boolean isUp() {
                try (Connection conn = replicaDataSource.getConnection()) {
                    return conn.isValid(1);
                } catch (Exception ex) {
                    return false;
                }
            }

            @Override
            public boolean critical() {
                return false;
            }
        };
    }

    @Bean
    @Primary
    public DataSource dataSource(@Qualifier("routingDataSource") DataSource routingDataSource) {
        LazyConnectionDataSourceProxy proxy = new LazyConnectionDataSourceProxy();
        proxy.setTargetDataSource(routingDataSource);
        proxy.setDefaultAutoCommit(true);
        proxy.setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        proxy.afterPropertiesSet();
        return proxy;
    }
}
