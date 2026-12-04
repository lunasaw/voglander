package io.github.lunasaw.voglander.service.task;

import java.time.LocalDateTime;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionOperations;

/** Drains pending executions of stopped tasks. In-flight claims are left for the worker or lease recovery. */
final class BusinessTaskCancellationReconciler implements Runnable {
    private final JdbcTemplate db;
    private final TransactionOperations tx;

    BusinessTaskCancellationReconciler(JdbcTemplate db, TransactionOperations tx) {
        this.db = db;
        this.tx = tx;
    }

    @Override public void run() {
        var candidates = db.queryForList("""
            SELECT task_id FROM tb_biz_task WHERE state='CANCELLING' ORDER BY update_time,task_id LIMIT 100
            """, String.class);
        for (String id : candidates) {
            tx.executeWithoutResult(status -> reconcile(id, LocalDateTime.now()));
        }
    }

    private void reconcile(String id, LocalDateTime now) {
        db.update("""
            UPDATE tb_biz_task_execution SET state='CANCELLED', finished_at=?, update_time=?,
              next_attempt_time=NULL, version=version+1
            WHERE task_id=? AND state IN ('PENDING','RETRY_WAIT')
            """, now, now, id);
        db.update("""
            UPDATE tb_biz_task SET state='CANCELLED', next_plan_time=NULL, completed_time=?, update_time=?,
              cancelled_count=planned_count-success_count-failed_count-missed_count, version=version+1
            WHERE task_id=? AND state='CANCELLING' AND NOT EXISTS (
              SELECT 1 FROM tb_biz_task_execution WHERE task_id=? AND state='RUNNING')
            """, now, now, id, id);
    }
}
