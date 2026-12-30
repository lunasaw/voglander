package io.github.lunasaw.voglander.repository.mapper.vision;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.LocalDateTime;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

/** Exercise the original release switch against only the P0 tables. */
class VisionTemplateVersionAccessTest {
    private static final String OFFICIAL = "builtin-person-presence";
    private JdbcTemplate db;
    private SqlSessionFactory sessions;

    @BeforeEach
    void setup(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("p0.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.63-vision-template.sql")).execute(source);
        var configuration = new MybatisConfiguration(new Environment("p0", new JdbcTransactionFactory(), source));
        configuration.setDatabaseId("sqlite");
        configuration.addMapper(VisionTemplateMapper.class);
        configuration.addMapper(VisionTemplateTaskMapper.class);
        configuration.addMapper(VisionOrchestrationMapper.class);
        configuration.addMapper(VisionPipelineTaskMapper.class);
        sessions = new MybatisSqlSessionFactoryBuilder().build(configuration);
        db = new JdbcTemplate(source);
        db.update("INSERT INTO tb_user(id,username,password) VALUES (31,'op','-'),(32,'review','-'),(33,'other','-')");
        db.update("INSERT INTO tb_role(id,role_name) VALUES (31,'op')");
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (31,31)");
        assertEquals(3, db.update("""
            INSERT INTO tb_role_menu(role_id,menu_id) SELECT 31,MIN(id) FROM tb_menu
            WHERE status=1 AND permission IN ('Device:Device:Query','Device:Cmd:Live','Image:Collection:Create')
            GROUP BY permission
            """));
        db.update("INSERT INTO tb_device(device_id,status,ip,port,server_ip) VALUES ('d',1,'127.0.0.1',1,'127.0.0.1')");
        db.update("INSERT INTO tb_device_channel(channel_id,device_id,status) VALUES ('c','d',1)");
        try (var session = sessions.openSession(true)) {
            assertEquals(1, session.getMapper(VisionOrchestrationMapper.class).createDraft(OFFICIAL, "1", LocalDateTime.now()));
        }
        for (int n = 1; n <= 2; n++) {
            db.update("""
                INSERT INTO tb_vision_orchestration_revision(revision_id,orchestration_id,revision_no,state,
                    graph_json,graph_sha256,created_at) VALUES (?,?,?,'PUBLISHED','{}','graph',CURRENT_TIMESTAMP)
                """, "r" + n, OFFICIAL, n);
        }
        switchTo("r1", 0);
        bind("t1", "r1");
        db.update("""
            INSERT INTO tb_vision_template_grant(release_id,user_id,device_id,channel_id,grant_id,can_use,can_review)
            VALUES ('r1',31,'d','c','use',1,0),('r1',32,'d','c','review',0,1)
            """);
    }

    private void bind(String task, String release) {
        db.update("""
            INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,biz_key,subject_type,subject_id,
                payload,payload_version,owner_type,owner_id)
            VALUES (?,'VISION_PIPELINE','task','ONCE','RUNNING','VISION_PERSON_TEMPLATE','CAMERA','c','{}',1,'USER','31')
            """, task);
        db.update("""
            INSERT INTO tb_vision_pipeline_task(task_id,orchestration_id,release_id,release_sha256,plan_sha256,
                device_id,channel_id,source_mode,create_time,update_time)
            VALUES (?,?,?,'graph','plan','d','c','DEVICE_CHANNEL',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """, task, OFFICIAL, release);
    }

    private void switchTo(String release, int expected) {
        try (var session = sessions.openSession(true)) {
            assertEquals(1, session.getMapper(VisionOrchestrationMapper.class)
                .publish(OFFICIAL, "1", expected, release, LocalDateTime.now()));
        }
    }

    @Test
    void switchAndRestoreKeepExecutionAndHistoryBoundToTheGrantedRelease() {
        assertBound("r1");
        switchTo("r2", 1);
        assertBound("r2");
        switchTo("r1", 2);
        assertBound("r1");
    }

    private void assertBound(String current) {
        try (var session = sessions.openSession()) {
            var grants = session.getMapper(VisionTemplateMapper.class);
            var tasks = session.getMapper(VisionTemplateTaskMapper.class);
            var worker = session.getMapper(VisionPipelineTaskMapper.class);
            assertEquals(current, grants.published());
            assertAll(
                () -> assertEquals("use", grants.useGrant(31, "r1", "d", "c")),
                () -> assertTrue(worker.hasAccess("t1")),
                () -> assertEquals(1, tasks.count(31, "31", 1)),
                () -> assertEquals(1, tasks.count(32, "32", 0)),
                () -> assertEquals(1, tasks.canReview(32, "t1")),
                () -> assertEquals(0, tasks.canReview(31, "t1")),
                () -> assertEquals(0, tasks.count(33, "33", 1)),
                () -> assertNull(grants.useGrant(31, "r2", "d", "c")),
                () -> assertNull(grants.useGrant(31, "r1", "other", "c")),
                () -> assertNull(grants.useGrant(31, "r1", "d", "other")));
        }
    }

    @Test
    void assignmentsNeverCrossVersionsCamerasOrAccountsAndFilteringPrecedesPaging() {
        switchTo("r2", 1);
        bind("t2", "r2");
        db.update("""
            INSERT INTO tb_vision_template_grant(release_id,user_id,device_id,channel_id,grant_id,can_use,can_review)
            VALUES ('r2',31,'d','elsewhere','channel',1,0),('r2',32,'other','c','device',0,1),
                   ('r2',33,'d','c','notOwner',1,0)
            """);
        try (var session = sessions.openSession()) {
            var tasks = session.getMapper(VisionTemplateTaskMapper.class);
            assertEquals(1, tasks.count(31, "31", 1));
            assertEquals(1, tasks.count(32, "32", 0));
            assertEquals(0, tasks.count(33, "33", 1));
            assertEquals("t1", tasks.page(32, "32", 0, 0, 1).get(0).taskId());
            assertEquals(0, tasks.canReview(32, "t2"));
            assertFalse(session.getMapper(VisionPipelineTaskMapper.class).hasAccess("t2"));
            assertEquals("t1", tasks.active("r1", "d", "c").taskId());
            assertEquals("t2", tasks.active("r2", "d", "c").taskId());
        }
        db.update("""
            INSERT INTO tb_vision_template_grant(release_id,user_id,device_id,channel_id,grant_id,can_use,can_review)
            VALUES ('r2',31,'d','c','use2',1,0),('r2',32,'d','c','review2',0,1)
            """);
        try (var session = sessions.openSession(true)) {
            var tasks = session.getMapper(VisionTemplateTaskMapper.class);
            var worker = session.getMapper(VisionPipelineTaskMapper.class);
            assertEquals(2, tasks.count(32, "32", 0));
            assertEquals("t2", tasks.page(32, "32", 0, 0, 1).get(0).taskId());
            assertEquals("t1", tasks.page(32, "32", 0, 1, 1).get(0).taskId());
            assertEquals(1, tasks.revoke("r1", "d", "c", "31"));
            assertFalse(worker.hasAccess("t1"));
            assertTrue(worker.hasAccess("t2"));
            assertEquals(1, tasks.canReview(32, "t1"));
        }
        db.update("DELETE FROM tb_vision_template_grant WHERE grant_id='review'");
        try (var session = sessions.openSession()) {
            var tasks = session.getMapper(VisionTemplateTaskMapper.class);
            assertEquals(0, tasks.canReview(32, "t1"));
            assertEquals(1, tasks.canReview(32, "t2"));
        }
    }

    @Test
    void disabledIdentitiesAndTamperedOrRevokedBindingsStillFailClosed() {
        switchTo("r2", 1);
        db.update("UPDATE tb_user SET status=0 WHERE id IN (31,32)");
        denied();
        db.update("UPDATE tb_user SET status=1 WHERE id IN (31,32)");
        db.update("UPDATE tb_vision_pipeline_task SET orchestration_id='mismatch'");
        denied();
        db.update("UPDATE tb_vision_pipeline_task SET orchestration_id=?", OFFICIAL);
        db.update("UPDATE tb_vision_orchestration SET owner_id='31'");
        denied();
        db.update("UPDATE tb_vision_orchestration SET owner_id='1',state='REVOKED'");
        denied();
        db.update("UPDATE tb_vision_orchestration SET state='ACTIVE'");
        db.update("UPDATE tb_vision_orchestration_revision SET revoked_at=CURRENT_TIMESTAMP WHERE revision_id='r1'");
        denied();
        db.update("UPDATE tb_vision_orchestration_revision SET revoked_at=NULL,state='REVOKED' WHERE revision_id='r1'");
        denied();
        db.update("UPDATE tb_vision_orchestration_revision SET state='PUBLISHED' WHERE revision_id='r1'");
        assertBound("r2");
        db.update("UPDATE tb_device_channel SET status=0 WHERE channel_id='c'");
        try (var session = sessions.openSession()) {
            assertFalse(session.getMapper(VisionPipelineTaskMapper.class).hasAccess("t1"));
            assertEquals(1, session.getMapper(VisionTemplateTaskMapper.class).canReview(32, "t1"));
        }
    }

    private void denied() {
        try (var session = sessions.openSession()) {
            var tasks = session.getMapper(VisionTemplateTaskMapper.class);
            assertFalse(session.getMapper(VisionPipelineTaskMapper.class).hasAccess("t1"));
            assertEquals(0, tasks.canReview(32, "t1"));
            assertEquals(0, tasks.count(31, "31", 1));
            assertEquals(0, tasks.count(32, "32", 0));
        }
    }

    @Test
    void revokedReleaseRetainsRequestBindingForConflictDetectionWithoutRestoringAccess() {
        switchTo("r2", 1);
        bind("t2", "r2");
        db.update("INSERT INTO tb_vision_template_request(user_id,request_digest,task_id) VALUES (31,'key','t1')");
        db.update("""
            INSERT INTO tb_vision_template_grant(release_id,user_id,device_id,channel_id,grant_id,can_use,can_review)
            VALUES ('r2',31,'d','c','use2',1,0)
            """);
        db.update("UPDATE tb_vision_orchestration_revision SET revoked_at=CURRENT_TIMESTAMP WHERE revision_id='r1'");
        try (var session = sessions.openSession()) {
            var tasks = session.getMapper(VisionTemplateTaskMapper.class);
            var grants = session.getMapper(VisionTemplateMapper.class);
            assertNull(grants.useGrant(31, "r1", "d", "c"));
            assertNull(tasks.byId("t1"));
            assertNull(tasks.replay(32, "key"));
            assertEquals("use2", grants.useGrant(31, "r2", "d", "c"));
            assertEquals("t2", tasks.active("r2", "d", "c").taskId());
            var binding = tasks.replay(31, "key");
            assertNotNull(binding);
            assertEquals("r1", binding.releaseId());
        }
    }

    @Test
    void additiveMigrationPreservesExistingAssignmentsRequestsAndDraftsOnReplay() {
        db.update("INSERT INTO tb_vision_template_request(user_id,request_digest,task_id) VALUES (31,'key','t1')");
        var grants = db.queryForList("SELECT * FROM tb_vision_template_grant ORDER BY grant_id");
        var task = db.queryForMap("SELECT * FROM tb_vision_pipeline_task WHERE task_id='t1'");
        var revisions = db.queryForList("SELECT * FROM tb_vision_orchestration_revision ORDER BY revision_id");
        var migration = new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.64-vision-template-draft.sql"));
        migration.execute(db.getDataSource());
        db.update("""
            INSERT INTO tb_vision_template_draft(draft_id,owner_id,request_digest,source_release_id,template_id,
                draft_mode,revision,version,state,graph_json,update_time)
            VALUES ('retained',1,'request','r1','root','COPY',1,1,'DRAFT','{}',CURRENT_TIMESTAMP)
            """);
        var draft = db.queryForMap("SELECT * FROM tb_vision_template_draft WHERE draft_id='retained'");
        migration.execute(db.getDataSource());
        assertEquals(draft, db.queryForMap("SELECT * FROM tb_vision_template_draft WHERE draft_id='retained'"));
        assertEquals(grants, db.queryForList("SELECT * FROM tb_vision_template_grant ORDER BY grant_id"));
        assertEquals(task, db.queryForMap("SELECT * FROM tb_vision_pipeline_task WHERE task_id='t1'"));
        assertEquals(revisions, db.queryForList("SELECT * FROM tb_vision_orchestration_revision ORDER BY revision_id"));
        try (var session = sessions.openSession()) {
            assertEquals("t1", session.getMapper(VisionTemplateTaskMapper.class).replay(31, "key").taskId());
        }
        assertBound("r1");
    }
}
