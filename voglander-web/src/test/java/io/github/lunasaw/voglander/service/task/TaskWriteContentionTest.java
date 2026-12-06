package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class TaskWriteContentionTest {
    @TempDir Path temporary;

    @Test
    void retriesStaleWalSnapshotAndObservesStopFenceBeforeCompletingTheWorker() throws Exception {
        var datasource = new DriverManagerDataSource("jdbc:sqlite:" + temporary.resolve("stop.db") + "?busy_timeout=500");
        var tx = new TransactionTemplate(new DataSourceTransactionManager(datasource));
        var jdbc = new JdbcTemplate(datasource);
        assertEquals("wal", jdbc.queryForObject("PRAGMA journal_mode=WAL", String.class));
        jdbc.execute("CREATE TABLE job (id INTEGER PRIMARY KEY, fence INTEGER, state TEXT, observations INTEGER)");
        jdbc.update("INSERT INTO job VALUES (1,1,'RUNNING',7)");
        var read = new CountDownLatch(1);
        var stopCommitted = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var worker = executor.submit(() -> TaskWriteContention.retry(() -> tx.execute(status -> {
                int fence = jdbc.queryForObject("SELECT fence FROM job WHERE id=1", Integer.class);
                if (attempts.incrementAndGet() == 1) {
                    read.countDown();
                    await(stopCommitted);
                }
                if (fence == 1) jdbc.update("UPDATE job SET observations=observations+1 WHERE id=1 AND fence=1");
                return jdbc.update("UPDATE job SET state='FINISHED' WHERE id=1");
            })));
            await(read);
            tx.executeWithoutResult(status -> jdbc.update("UPDATE job SET fence=2, state='STOPPING' WHERE id=1"));
            assertEquals("STOPPING", jdbc.queryForObject("SELECT state FROM job", String.class));
            stopCommitted.countDown();
            assertEquals(1, worker.get(5, TimeUnit.SECONDS));
            assertEquals(2, attempts.get(), "First transaction must see real SQLITE_BUSY_SNAPSHOT");
            assertEquals(7, jdbc.queryForObject("SELECT observations FROM job", Integer.class));
            assertEquals("FINISHED", jdbc.queryForObject("SELECT state FROM job", String.class));
        } finally {
            stopCommitted.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void doesNotRetryUnrelatedFailure() {
        var attempts = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> TaskWriteContention.retry(() -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("not a transient DB error");
        }));
        assertEquals(1, attempts.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }
}
