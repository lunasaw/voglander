package io.github.lunasaw.voglander.repository.vision;

import java.util.List;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Persistence boundary. Callers must authorize the task before reading through this class. */
@Repository
@ConditionalOnProperty(name = "voglander.vision.enabled", havingValue = "true")
public class VisionEventStore {
    private final JdbcTemplate db;

    public VisionEventStore(JdbcTemplate db) {
        this.db = db;
    }

    public record Row(String eventId, long occurredMs, String eventJson) {}

    /** Runs only as part of the authoritative task-completion transaction. */
    public void complete(String taskId, String executionId, String summaryJson, List<Row> events) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Vision batch writes require a task completion transaction");
        }
        if (batch(taskId, executionId).isPresent()) return;
        db.update("INSERT INTO tb_vision_task_batch(task_id,execution_id,result_json) VALUES(?,?,?)",
            taskId, executionId, summaryJson);
        for (Row row : events) {
            db.update("INSERT INTO tb_vision_observation(task_id,event_id,execution_id,occurred_ms,event_json) VALUES(?,?,?,?,?)",
                taskId, row.eventId(), executionId, row.occurredMs(), row.eventJson());
        }
    }

    public Optional<String> batch(String taskId, String executionId) {
        return db.query("SELECT result_json FROM tb_vision_task_batch WHERE task_id=? AND execution_id=?",
            (rs, index) -> rs.getString(1), taskId, executionId).stream().findFirst();
    }

    public Optional<String> event(String taskId, String eventId) {
        return db.query("SELECT event_json FROM tb_vision_observation WHERE task_id=? AND event_id=?",
            (rs, index) -> rs.getString(1), taskId, eventId).stream().findFirst();
    }

    public record BatchRow(String executionId, String resultJson) {}

    public List<BatchRow> history(String taskId, int limit) {
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("Invalid page");
        return db.query("""
            SELECT b.execution_id,b.result_json FROM tb_vision_task_batch b
            JOIN tb_biz_task_execution e ON e.task_id=b.task_id AND e.execution_id=b.execution_id
            WHERE b.task_id=? ORDER BY e.planned_at DESC,b.execution_id DESC LIMIT ?
            """, (row, idx) -> new BatchRow(row.getString(1), row.getString(2)), taskId, limit);
    }

    public List<Row> events(String taskId, long offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 200) throw new IllegalArgumentException("Invalid page");
        return db.query("""
            SELECT event_id, occurred_ms, event_json FROM tb_vision_observation
            WHERE task_id=? ORDER BY occurred_ms,event_id LIMIT ? OFFSET ?
            """, (rs, index) -> new Row(rs.getString(1), rs.getLong(2), rs.getString(3)), taskId, limit, offset);
    }

    /** Stable backwards pagination, even while later observations are being inserted. */
    public List<Row> recentEvents(String taskId, String beforeEventId, int limit) {
        if (limit < 1 || limit > 201) throw new IllegalArgumentException("Invalid page");
        org.springframework.jdbc.core.RowMapper<Row> read =
            (rs, index) -> new Row(rs.getString(1), rs.getLong(2), rs.getString(3));
        if (beforeEventId == null) {
            return db.query("""
                SELECT event_id, occurred_ms, event_json FROM tb_vision_observation
                WHERE task_id=? ORDER BY occurred_ms DESC,event_id DESC LIMIT ?
                """, read, taskId, limit);
        }
        return db.query("""
            SELECT event_id, occurred_ms, event_json FROM tb_vision_observation
            WHERE task_id=? AND (occurred_ms,event_id) < (
                SELECT occurred_ms,event_id FROM tb_vision_observation WHERE task_id=? AND event_id=?
            )
            ORDER BY occurred_ms DESC,event_id DESC LIMIT ?
            """, read, taskId, taskId, beforeEventId, limit);
    }
}
