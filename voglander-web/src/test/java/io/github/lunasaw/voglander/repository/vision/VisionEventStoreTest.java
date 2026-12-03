package io.github.lunasaw.voglander.repository.vision;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import static org.junit.jupiter.api.Assertions.*;

class VisionEventStoreTest {
    @TempDir Path temp;

    @Test void replayIsIdempotentAndHistoryRemainsTaskScopedAfterReopen() {
        SQLiteDataSource source = dataSource();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var store = new VisionEventStore(new JdbcTemplate(source));
        var later = new VisionEventStore.Row("later", 2_000L, "{\"box\":[3,4,5,6]}");
        var earlier = new VisionEventStore.Row("earlier", 1_000L, "{}");
        tx.executeWithoutResult(s -> store.complete("task1", "run1", "{\"hits\":2}", List.of(later, earlier)));
        tx.executeWithoutResult(s -> store.complete("task1", "run1", "{\"hits\":0}", List.of()));
        tx.executeWithoutResult(s -> store.complete("task2", "run2", "{\"hits\":1}", List.of(later)));

        var reopened = new VisionEventStore(new JdbcTemplate(dataSource()));
        assertEquals(List.of(earlier, later), reopened.events("task1", 0, 50));
        assertEquals(List.of(later), reopened.events("task2", 0, 50));
        assertTrue(reopened.events("unrelated", 0, 50).isEmpty());
        assertEquals("{\"hits\":2}", reopened.batch("task1", "run1").orElseThrow());
        assertTrue(reopened.batch("task2", "run1").isEmpty());
    }

    @Test void eventsAndSummaryRollbackTogether() {
        SQLiteDataSource source = dataSource();
        var store = new VisionEventStore(new JdbcTemplate(source));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.executeWithoutResult(s -> {
            store.complete("task1", "run1", "{}", List.of(new VisionEventStore.Row("event1", 1, "{}")));
            s.setRollbackOnly();
        });
        assertTrue(store.events("task1", 0, 50).isEmpty());
        assertTrue(store.batch("task1", "run1").isEmpty());
    }

    private SQLiteDataSource dataSource() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + temp.resolve("vision.db").toAbsolutePath());
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.11-vision-task-events.sql")).execute(ds);
        return ds;
    }
}
