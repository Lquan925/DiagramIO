package com.diagramio.infrastructure.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Kiểm chứng {@link LazyConnectionDataSourceProxy} kết hợp {@link ReplicationRoutingDataSource}
 * và {@link DataSourceTransactionManager}: đảm bảo kết nối JDBC chỉ được lấy sau khi
 * cờ {@code readOnly} của giao dịch đã được thiết lập.
 */
class LazyRoutingTransactionTest {

    @AfterEach
    void tearDown() {
        DataSourceContextHolder.clear();
    }

    @Test
    void routesReadOnlyTransactionToReplicaAndWriteOrForcePrimaryToPrimary() throws Exception {
        DataSource primaryDs = mockDataSourceWithSelectValue(1);
        DataSource replicaDs = mockDataSourceWithSelectValue(2);

        ReplicationRoutingDataSource routing = new ReplicationRoutingDataSource(true);
        routing.setTargetDataSources(Map.of(
                DataSourceType.PRIMARY, primaryDs,
                DataSourceType.REPLICA, replicaDs));
        routing.setDefaultTargetDataSource(primaryDs);
        routing.afterPropertiesSet();

        LazyConnectionDataSourceProxy lazyDs = new LazyConnectionDataSourceProxy();
        lazyDs.setTargetDataSource(routing);
        lazyDs.setDefaultAutoCommit(true);
        lazyDs.setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        lazyDs.afterPropertiesSet();
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(lazyDs);

        TransactionTemplate readOnlyTx = new TransactionTemplate(txManager);
        readOnlyTx.setReadOnly(true);

        TransactionTemplate writeTx = new TransactionTemplate(txManager);
        writeTx.setReadOnly(false);

        // 1. Giao dịch readOnly = true -> lấy connection từ Replica
        Integer replicaResult = readOnlyTx.execute(status -> querySingleInt(lazyDs));
        assertThat(replicaResult).isEqualTo(2);
        verify(replicaDs, times(1)).getConnection();
        verifyNoInteractions(primaryDs);

        // 2. Giao dịch readOnly = false -> lấy connection từ Primary
        Integer primaryResult = writeTx.execute(status -> querySingleInt(lazyDs));
        assertThat(primaryResult).isEqualTo(1);
        verify(primaryDs, times(1)).getConnection();

        // 3. Giao dịch readOnly = true nhưng bọc executeOnPrimary -> ép về Primary
        Integer forcedPrimaryResult = DataSourceContextHolder.executeOnPrimary(
                () -> readOnlyTx.execute(status -> querySingleInt(lazyDs)));
        assertThat(forcedPrimaryResult).isEqualTo(1);
        verify(primaryDs, times(2)).getConnection();
        verify(replicaDs, times(1)).getConnection();
    }

    private static DataSource mockDataSourceWithSelectValue(int value) throws Exception {
        DataSource ds = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement("SELECT 1")).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getInt(1)).thenReturn(value);
        return ds;
    }

    private static int querySingleInt(DataSource ds) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT 1");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }
}
