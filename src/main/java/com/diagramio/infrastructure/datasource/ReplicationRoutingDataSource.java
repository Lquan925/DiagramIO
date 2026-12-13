package com.diagramio.infrastructure.datasource;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Bộ định tuyến DataSource giữa PostgreSQL Primary và Read Replica (CQRS + Replication).
 *
 * <p>Quy tắc định tuyến:
 * <ol>
 *   <li>Nếu instance mang vai trò {@code command} ({@code replicaRoutingEnabled = false}) → luôn về {@link DataSourceType#PRIMARY}.</li>
 *   <li>Nếu luồng hiện tại đang bật {@link DataSourceContextHolder#isForcePrimary()} (read-your-own-writes, export job status) → về {@link DataSourceType#PRIMARY}.</li>
 *   <li>Nếu đang ở trong giao dịch {@code @Transactional(readOnly = true)} → định tuyến sang {@link DataSourceType#REPLICA}.</li>
 *   <li>Mọi trường hợp còn lại (giao dịch ghi, không có giao dịch, Flyway) → về {@link DataSourceType#PRIMARY}.</li>
 * </ol>
 */
public class ReplicationRoutingDataSource extends AbstractRoutingDataSource {

    private final boolean replicaRoutingEnabled;

    public ReplicationRoutingDataSource(boolean replicaRoutingEnabled) {
        this.replicaRoutingEnabled = replicaRoutingEnabled;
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

    public boolean isReplicaRoutingEnabled() {
        return replicaRoutingEnabled;
    }
}
