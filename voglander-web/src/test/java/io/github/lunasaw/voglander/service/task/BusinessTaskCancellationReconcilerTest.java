package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

class BusinessTaskCancellationReconcilerTest {
    @TempDir Path tmp;

    @Test void abandonsFutureRunsButWaitsForAnInFlightClaim() {
        SQLiteDataSource source=new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + tmp.resolve("cancel.db"));
        var db=new JdbcTemplate(source);
        db.execute("""
          CREATE TABLE tb_biz_task(task_id TEXT PRIMARY KEY,state TEXT,next_plan_time TEXT,planned_count INT,
            success_count INT,failed_count INT,missed_count INT,cancelled_count INT,completed_time TEXT,update_time TEXT,version INT)
          """);
        db.execute("""
          CREATE TABLE tb_biz_task_execution(execution_id TEXT PRIMARY KEY,task_id TEXT,state TEXT,finished_at TEXT,
            update_time TEXT,next_attempt_time TEXT,version INT)
          """);
        db.update("INSERT INTO tb_biz_task VALUES('t','CANCELLING','future',10,2,0,1,0,NULL,NULL,0)");
        db.update("INSERT INTO tb_biz_task_execution VALUES('e1','t','PENDING',NULL,NULL,'future',0)");
        db.update("INSERT INTO tb_biz_task_execution VALUES('e2','t','RUNNING',NULL,NULL,NULL,0)");
        var reconcile=new BusinessTaskCancellationReconciler(db, new TransactionTemplate(new DataSourceTransactionManager(source)));
        reconcile.run();
        assertEquals("CANCELLING",db.queryForObject("SELECT state FROM tb_biz_task WHERE task_id='t'",String.class));
        assertEquals("CANCELLED",db.queryForObject("SELECT state FROM tb_biz_task_execution WHERE execution_id='e1'",String.class));
        db.update("UPDATE tb_biz_task_execution SET state='FAILED' WHERE execution_id='e2'");
        db.update("UPDATE tb_biz_task SET failed_count=1 WHERE task_id='t'");
        reconcile.run();
        assertEquals("CANCELLED",db.queryForObject("SELECT state FROM tb_biz_task WHERE task_id='t'",String.class));
        assertEquals(6,db.queryForObject("SELECT cancelled_count FROM tb_biz_task WHERE task_id='t'",Integer.class));
        assertNull(db.queryForObject("SELECT next_plan_time FROM tb_biz_task WHERE task_id='t'",String.class));
    }
}
