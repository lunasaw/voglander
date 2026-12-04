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
        new JdbcTemplate(source).execute("CREATE TABLE tb_biz_task_execution (task_id VARCHAR(64), execution_id VARCHAR(64), planned_at TEXT)");
        new JdbcTemplate(source).update("INSERT INTO tb_biz_task_execution VALUES ('task1','run1','2026-12-03T09:00:00'),('task2','run2','2026-12-03T09:01:00')");
        assertEquals(List.of(new VisionEventStore.BatchRow("run1", "{\"hits\":2}")), reopened.history("task1", 50));
    }

    @Test void newestPageDoesNotFreezeAtFirst200AndCursorSurvivesNewEventsAndTimestampTies() {
        SQLiteDataSource source = dataSource();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var store = new VisionEventStore(new JdbcTemplate(source));
        var initial = java.util.stream.IntStream.rangeClosed(1, 205)
            .mapToObj(i -> new VisionEventStore.Row(String.format("%064x", i), i / 2, "{}")).toList();
        tx.executeWithoutResult(s -> store.complete("task1", "run1", "{}", initial));
        var recent = store.recentEvents("task1", null, 200);
        assertEquals(initial.get(initial.size() - 1), recent.get(0));
        assertEquals(initial.get(5), recent.get(recent.size() - 1));
        var fresh = new VisionEventStore.Row("fresh", 999, "{}");
        tx.executeWithoutResult(s -> store.complete("task1", "run2", "{}", List.of(fresh)));
        tx.executeWithoutResult(s -> store.complete("task2", "run3", "{}", List.of(fresh)));
        assertEquals(fresh, store.recentEvents("task1", null, 200).get(0));
        var older = store.recentEvents("task1", recent.get(recent.size() - 1).eventId(), 200);
        assertEquals(5, older.size());
        assertEquals(initial.get(4), older.get(0));
        assertEquals(initial.get(0), older.get(older.size() - 1));
        assertTrue(store.recentEvents("task2", recent.get(recent.size() - 1).eventId(), 200).isEmpty());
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
