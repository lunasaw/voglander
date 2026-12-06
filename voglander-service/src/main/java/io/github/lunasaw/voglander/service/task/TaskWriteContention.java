package io.github.lunasaw.voglander.service.task;

import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Retry a complete, rolled-back unit of database work, never the handler or provider side effects. */
final class TaskWriteContention {
    private static final int MAX_ATTEMPTS = 6;

    private TaskWriteContention() {}

    static <T> T retry(Supplier<T> transaction) {
        for (int attempt = 1;; attempt++) {
            try {
                return transaction.get();
            } catch (RuntimeException failure) {
                // A read-before-write SQLite transaction cannot upgrade a stale WAL snapshot even with busy_timeout.
                // Its next attempt must begin outside the failed transaction to obtain a fresh snapshot.
                if (!(failure instanceof DataAccessException) || attempt >= MAX_ATTEMPTS || TransactionSynchronizationManager.isActualTransactionActive()
                    || Thread.currentThread().isInterrupted() || !sqliteBusy(failure)) throw failure;
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10L, 20L * attempt + 1L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    failure.addSuppressed(interrupted);
                    throw failure;
                }
            }
        }
    }

    private static boolean sqliteBusy(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && (sql.getErrorCode() & 0xff) == 5
                && sql.getMessage() != null && sql.getMessage().contains("SQLITE_BUSY")) return true;
        }
        return false;
    }
}
