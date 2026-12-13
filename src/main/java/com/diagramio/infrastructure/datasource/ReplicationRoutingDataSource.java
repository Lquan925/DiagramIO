package com.diagramio.infrastructure.datasource;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Bộ định tuyến DataSource giữa PostgreSQL Primary và Read Replica theo CQRS và Replication.
 *
 * <p>Quy tắc định tuyến:
 * <ol>
 *   <li>Nếu instance mang vai trò {@code command} với {@code replicaRoutingEnabled = false} -> luôn về {@link DataSourceType#PRIMARY}.</li>
 *   <li>Nếu luồng hiện tại đang bật {@link DataSourceContextHolder#isForcePrimary()} cho read-your-own-writes hoặc export job status -> về {@link DataSourceType#PRIMARY}.</li>
 *   <li>Nếu đang ở trong giao dịch {@code @Transactional(readOnly = true)} -> định tuyến sang {@link DataSourceType#REPLICA} qua Circuit Breaker và fallback về {@link DataSourceType#PRIMARY}.</li>
 *   <li>Mọi trường hợp còn lại như giao dịch ghi, không có giao dịch hoặc Flyway -> về {@link DataSourceType#PRIMARY}.</li>
 * </ol>
 */
public class ReplicationRoutingDataSource extends AbstractRoutingDataSource {

    private static final Logger log = LoggerFactory.getLogger(ReplicationRoutingDataSource.class);

    private final boolean replicaRoutingEnabled;
    private final DataSource primaryDataSource;
    private final DataSource replicaDataSource;
    private final Supplier<CircuitBreaker> circuitBreakerSupplier;
    private volatile CircuitBreaker cachedCircuitBreaker;

    public ReplicationRoutingDataSource(boolean replicaRoutingEnabled) {
        this(replicaRoutingEnabled, null, null, (Supplier<CircuitBreaker>) null);
    }

    public ReplicationRoutingDataSource(boolean replicaRoutingEnabled,
                                        DataSource primaryDataSource,
                                        DataSource replicaDataSource,
                                        CircuitBreaker readReplicaCircuitBreaker) {
        this(replicaRoutingEnabled, primaryDataSource, replicaDataSource,
                readReplicaCircuitBreaker == null ? null : () -> readReplicaCircuitBreaker);
    }

    public ReplicationRoutingDataSource(boolean replicaRoutingEnabled,
                                        DataSource primaryDataSource,
                                        DataSource replicaDataSource,
                                        Supplier<CircuitBreaker> circuitBreakerSupplier) {
        this.replicaRoutingEnabled = replicaRoutingEnabled;
        this.primaryDataSource = primaryDataSource;
        this.replicaDataSource = replicaDataSource;
        this.circuitBreakerSupplier = circuitBreakerSupplier;
    }

    @Override
    protected Object determineCurrentLookupKey() {
        if (!replicaRoutingEnabled) {
            return DataSourceType.PRIMARY;
        }
        if (DataSourceContextHolder.isForcePrimary()) {
            return DataSourceType.PRIMARY;
        }
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            return DataSourceType.REPLICA;
        }
        return DataSourceType.PRIMARY;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return getConnectionWithFallback(DataSource::getConnection);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return getConnectionWithFallback(ds -> ds.getConnection(username, password));
    }

    public boolean isReplicaRoutingEnabled() {
        return replicaRoutingEnabled;
    }

    private Connection getConnectionWithFallback(SqlConnectionFunction supplier) throws SQLException {
        Object lookupKey = determineCurrentLookupKey();
        CircuitBreaker cb = resolveCircuitBreaker();
        if (!DataSourceType.REPLICA.equals(lookupKey)
                || cb == null
                || replicaDataSource == null
                || primaryDataSource == null) {
            if (DataSourceType.PRIMARY.equals(lookupKey) && primaryDataSource != null) {
                return supplier.apply(primaryDataSource);
            }
            return supplier.apply(determineTargetDataSource());
        }
        try {
            return cb.executeCheckedSupplier(() -> supplier.apply(replicaDataSource));
        } catch (CallNotPermittedException ex) {
            log.warn("Read replica circuit breaker {} is {}, falling back to primary",
                    cb.getName(), cb.getState());
            return supplier.apply(primaryDataSource);
        } catch (SQLException | RuntimeException ex) {
            log.warn("Failed to acquire read replica connection, falling back to primary: {}",
                    ex.getMessage());
            return supplier.apply(primaryDataSource);
        } catch (Throwable ex) {
            if (ex instanceof Error error) {
                throw error;
            }
            throw new SQLException("Unexpected error acquiring read replica connection", ex);
        }
    }

    private CircuitBreaker resolveCircuitBreaker() {
        CircuitBreaker current = this.cachedCircuitBreaker;
        if (current != null || circuitBreakerSupplier == null) {
            return current;
        }
        CircuitBreaker resolved = circuitBreakerSupplier.get();
        if (resolved != null) {
            this.cachedCircuitBreaker = resolved;
        }
        return resolved;
    }

    @FunctionalInterface
    private interface SqlConnectionFunction {
        Connection apply(DataSource dataSource) throws SQLException;
    }
}
