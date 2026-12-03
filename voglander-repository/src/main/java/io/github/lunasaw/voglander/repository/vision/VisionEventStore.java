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

    public List<Row> events(String taskId, long offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 200) throw new IllegalArgumentException("Invalid page");
        return db.query("""
            SELECT event_id, occurred_ms, event_json FROM tb_vision_observation
            WHERE task_id=? ORDER BY occurred_ms,event_id LIMIT ? OFFSET ?
            """, (rs, index) -> new Row(rs.getString(1), rs.getLong(2), rs.getString(3)), taskId, limit, offset);
    }
}
