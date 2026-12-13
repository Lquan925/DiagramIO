package com.diagramio.infrastructure.resilience;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Chỉ retry lỗi hạ tầng tạm thời khi không nằm trong transaction PostgreSQL đang mở. */
public class IdempotentReadRetryPredicate implements Predicate<Throwable> {

    @Override
    public boolean test(Throwable throwable) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return false;
        }
        return hasRetryableCause(throwable);
    }

    private static boolean hasRetryableCause(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof TransientDataAccessException
                    || current instanceof DataAccessResourceFailureException
                    || current instanceof IOException
                    || current instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }
}
