package com.diagramio.infrastructure.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ReplicationRoutingDataSourceTest {

    @AfterEach
    void tearDown() {
        DataSourceContextHolder.clear();
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }

    @Test
    void queryNodeRoutesReadOnlyTransactionToReplica() {
        ReplicationRoutingDataSource routing = new ReplicationRoutingDataSource(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);

        assertThat(routing.determineCurrentLookupKey()).isEqualTo(DataSourceType.REPLICA);
    }

    @Test
    void queryNodeRoutesWriteTransactionToPrimary() {
        ReplicationRoutingDataSource routing = new ReplicationRoutingDataSource(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);

        assertThat(routing.determineCurrentLookupKey()).isEqualTo(DataSourceType.PRIMARY);
    }

    @Test
    void forcePrimaryOverridesReadOnlyTransactionAndSupportsNesting() {
        ReplicationRoutingDataSource routing = new ReplicationRoutingDataSource(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);

        DataSourceType innerResult = DataSourceContextHolder.executeOnPrimary(() -> {
            assertThat(routing.determineCurrentLookupKey()).isEqualTo(DataSourceType.PRIMARY);
            DataSourceContextHolder.runOnPrimary(() ->
                    assertThat(routing.determineCurrentLookupKey()).isEqualTo(DataSourceType.PRIMARY));
            // Sau khi thoát mức lồng bên trong, mức ngoài vẫn còn hiệu lực
            return (DataSourceType) routing.determineCurrentLookupKey();
        });

        assertThat(innerResult).isEqualTo(DataSourceType.PRIMARY);
        // Sau khi thoát hẳn, quay về Replica cho giao dịch readOnly
        assertThat(DataSourceContextHolder.isForcePrimary()).isFalse();
        assertThat(routing.determineCurrentLookupKey()).isEqualTo(DataSourceType.REPLICA);
    }

    @Test
    void forcePrimaryCleansUpThreadLocalWhenActionThrows() {
        assertThatThrownBy(() -> DataSourceContextHolder.executeOnPrimary(() -> {
            assertThat(DataSourceContextHolder.isForcePrimary()).isTrue();
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(DataSourceContextHolder.isForcePrimary()).isFalse();
    }

    @Test
    void commandNodeAlwaysRoutesToPrimaryEvenForReadOnlyTransactions() {
        ReplicationRoutingDataSource routing = new ReplicationRoutingDataSource(false);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);

        assertThat(routing.determineCurrentLookupKey()).isEqualTo(DataSourceType.PRIMARY);
    }
}
