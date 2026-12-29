package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionFrameRetentionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionFrameRetentionManager.StorageScope;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionAssetRetentionRequestMapper;

class VisionFrameRetentionWorkerTest {
    private static final Instant NOW = Instant.parse("2026-12-29T03:04:05Z");
    private static final LocalDateTime LOCAL = LocalDateTime.ofInstant(NOW, ZoneId.systemDefault());
    private static final StorageScope LOCAL_STORE = new StorageScope("LOCAL", "local", null);
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final ImageProperties properties = new ImageProperties();
    private VisionFrameRetentionManager manager;

    @BeforeEach
    void prepare() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql")).execute(source);
        var config = new MybatisConfiguration();
        config.setDatabaseId("sqlite");
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        factory.setMapperLocations(new ClassPathResource("mapper/ImageAssetMapper.xml"),
            new ClassPathResource("mapper/VisionAssetRetentionRequestMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        var assets = new ImageAssetManager();
        setField(assets, "assetMapper", session.getMapper(ImageAssetMapper.class));
        manager = new VisionFrameRetentionManager(session.getMapper(VisionAssetRetentionRequestMapper.class),
            assets, new TransactionTemplate(new DataSourceTransactionManager(source)));
    }

    @AfterEach
    void close() {
        source.destroy();
    }

    @Test
    void promotesExpiredEvidenceAtomicallyAndIgnoresStaleReplay() {
        frame("evidence");
        request("evidence");
        var stale = manager.dueRequests(LOCAL).get(0);
        at(0).retainEvidence();
        assertEquals("EVENT_EVIDENCE", asset("evidence", "retention_policy"));
        assertNull(asset("evidence", "expires_at"));
        assertEquals("SUCCEEDED", retention("evidence", "status"));
        assertEquals("1", retention("evidence", "attempt_count"));
        assertNull(retention("evidence", "last_error"));
        manager.retain(stale, LOCAL);
        at(3600).cleanupExpired();
        assertEquals("1", asset("evidence", "version"));
        assertEquals("1", retention("evidence", "attempt_count"));
        verifyNoInteractions(storage);
    }

    @Test
    void failedAcknowledgementRollsBackUpgradeAndRetriesWithoutTouchingOtherRequests() {
        frame("blocked");
        request("blocked");
        frame("other");
        request("other");
        db.execute("""
            CREATE TRIGGER reject_ack BEFORE UPDATE ON tb_vision_asset_retention_request
            WHEN NEW.asset_id='blocked' AND NEW.status='SUCCEEDED'
            BEGIN SELECT RAISE(ABORT,'private failure'); END
            """);
        at(0).retainEvidence();
        assertEquals("SUCCEEDED", retention("other", "status"));
        assertEquals("FRAME", asset("blocked", "retention_policy"));
        assertEquals("PENDING", retention("blocked", "status"));
        assertEquals("VISION_ASSET_RETENTION_FAILED", retention("blocked", "last_error"));
        at(1).retainEvidence();
        at(1).cleanupExpired();
        assertEquals("1", retention("blocked", "attempt_count"));
        db.execute("DROP TRIGGER reject_ack");
        at(60).retainEvidence();
        assertEquals("SUCCEEDED", retention("blocked", "status"));
        assertEquals("2", retention("blocked", "attempt_count"));
        assertNull(retention("blocked", "next_retry_at"));
        assertNull(retention("blocked", "last_error"));
        verifyNoInteractions(storage);
    }

    @Test
    void ownershipAndPolicyMismatchesExhaustToManualAndStillProtectTheObject() {
        for (String id : new String[]{"owner", "task", "source", "policy", "type"}) {
            frame(id);
            request(id);
        }
        db.update("UPDATE tb_image_asset SET owner_id='foreign' WHERE asset_id='owner'");
        db.update("UPDATE tb_vision_asset_retention_request SET task_id='foreign' WHERE asset_id='task'");
        db.update("UPDATE tb_image_asset_source SET source_type='USER_UPLOAD' WHERE asset_id='source'");
        db.update("UPDATE tb_vision_asset_retention_request SET requested_policy='UNSUPPORTED' WHERE asset_id='policy'");
        db.update("UPDATE tb_image_asset SET owner_type='USER' WHERE asset_id='type'");
        for (int elapsed : new int[]{0, 60, 120, 3600}) {
            at(elapsed).retainEvidence();
            at(elapsed).cleanupExpired();
        }
        assertEquals(5, count("SELECT COUNT(*) FROM tb_image_asset WHERE status='AVAILABLE' AND retention_policy='FRAME'"));
        assertEquals(5, count("""
            SELECT COUNT(*) FROM tb_vision_asset_retention_request
            WHERE status='MANUAL' AND attempt_count=3 AND next_retry_at IS NULL
            """));
        verifyNoInteractions(storage);
    }

    @Test
    void lateRequestVetoesClaimAndStaleProcessingCanRecoverAfterGrace() {
        frame("late");
        var candidate = manager.expiredFrames(LOCAL_STORE, LOCAL).get(0);
        request("late");
        assertFalse(manager.claimExpired(candidate, LOCAL_STORE, LOCAL));
        db.update("UPDATE tb_vision_asset_retention_request SET status='PROCESSING'");
        at(0).retainEvidence();
        assertEquals("PROCESSING", retention("late", "status"));
        at(1800).cleanupExpired();
        assertEquals("AVAILABLE", asset("late", "status"));
        at(1800).retainEvidence();
        assertEquals("SUCCEEDED", retention("late", "status"));
        verifyNoInteractions(storage);
    }

    @Test
    void cleanupChecksSourcePolicyProviderAndTimeOnScanAndClaim() {
        for (String id : new String[]{"future", "source", "task", "owner", "policy", "node", "provider", "manual"}) {
            frame(id);
        }
        db.update("UPDATE tb_image_asset SET expires_at=? WHERE asset_id='future'", LOCAL.plusSeconds(1).toString().replace('T', ' '));
        db.update("UPDATE tb_image_asset_source SET source_type='USER_UPLOAD' WHERE asset_id='source'");
        db.update("UPDATE tb_image_asset_source SET source_task_id='other' WHERE asset_id='task'");
        db.update("UPDATE tb_image_asset SET owner_type='USER' WHERE asset_id='owner'");
        db.update("UPDATE tb_image_asset SET retention_policy='EVENT_EVIDENCE' WHERE asset_id='policy'");
        db.update("UPDATE tb_image_asset SET storage_node_id='other' WHERE asset_id='node'");
        db.update("UPDATE tb_image_asset SET storage_provider='MINIO',storage_bucket='frames' WHERE asset_id='provider'");
        db.update("UPDATE tb_image_asset SET status='DELETE_FAILED' WHERE asset_id='manual'");
        at(0).cleanupExpired();
        verifyNoInteractions(storage);
        var candidate = manager.expiredFrames(LOCAL_STORE, LOCAL.plusSeconds(1)).get(0);
        db.update("UPDATE tb_image_asset SET retention_policy='EVENT_EVIDENCE' WHERE asset_id='future'");
        assertFalse(manager.claimExpired(candidate, LOCAL_STORE, LOCAL.plusSeconds(1)));
        properties.getStorage().setProvider("MINIO");
        properties.getStorage().getMinio().setBucket("other");
        at(1).cleanupExpired();
        verifyNoInteractions(storage);
    }

    @Test
    void deletionIsOutsideTransactionAndRetriesAfterProviderFailure() throws Exception {
        frame("expired");
        when(storage.delete("images/expired.jpg")).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals("DELETING", asset("expired", "status"));
            assertEquals("EXPIRED", asset("expired", "delete_reason"));
            throw new IOException("private/path");
        }).thenReturn(false);
        when(storage.exists("images/expired.jpg")).thenReturn(false);
        at(0).cleanupExpired();
        assertEquals("DELETE_FAILED", asset("expired", "status"));
        assertEquals("VISION_FRAME_TTL_DELETE_FAILED", asset("expired", "failure_code"));
        at(1).cleanupExpired();
        verify(storage).delete("images/expired.jpg");
        at(60).cleanupExpired();
        at(3600).cleanupExpired();
        assertEquals("DELETED", asset("expired", "status"));
        assertNull(asset("expired", "failure_code"));
        verify(storage, times(2)).delete("images/expired.jpg");
    }

    @Test
    void repeatedProviderFailureStopsWithManualMarkerWithoutBlockingNextFrame() throws Exception {
        frame("failed");
        frame("ok");
        when(storage.delete("images/failed.jpg")).thenReturn(false);
        when(storage.exists("images/failed.jpg")).thenReturn(true);
        when(storage.delete("images/ok.jpg")).thenReturn(true);
        for (int elapsed : new int[]{0, 60, 120, 3600}) at(elapsed).cleanupExpired();
        assertEquals("DELETED", asset("ok", "status"));
        assertEquals("DELETE_FAILED", asset("failed", "status"));
        assertEquals("VISION_FRAME_TTL_DELETE_MANUAL", asset("failed", "failure_code"));
        verify(storage, times(3)).delete("images/failed.jpg");
    }

    @Test
    void staleDeletionIsReclaimedButOldSnapshotCannotClaimTwice() throws Exception {
        frame("lost");
        var frame = manager.expiredFrames(LOCAL_STORE, LOCAL).get(0);
        assertTrue(manager.claimExpired(frame, LOCAL_STORE, LOCAL));
        assertFalse(manager.claimExpired(frame, LOCAL_STORE, LOCAL));
        at(1).cleanupExpired();
        verifyNoInteractions(storage);
        when(storage.delete("images/lost.jpg")).thenReturn(true);
        at(600).cleanupExpired();
        assertEquals("DELETED", asset("lost", "status"));
        verify(storage).delete("images/lost.jpg");
    }

    @Test
    void maintenanceRegistersTwoBoundedScans() {
        var registrar = new ScheduledTaskRegistrar();
        at(0).configureTasks(registrar);
        assertEquals(2, registrar.getFixedDelayTaskList().size());
    }

    private VisionFrameRetentionWorker at(int seconds) {
        return new VisionFrameRetentionWorker(manager, storage, properties, Clock.fixed(NOW.plusSeconds(seconds), ZoneId.systemDefault()));
    }

    private void frame(String id) {
        db.update("""
            INSERT INTO tb_image_asset(asset_id,asset_name,storage_provider,storage_key,content_type,image_format,
                file_size,width,height,checksum,captured_at,ingested_at,owner_type,owner_id,retention_policy,expires_at)
            VALUES(?,?,'LOCAL',?,'image/jpeg','JPEG',1,1,1,'checksum',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,
                'VISION_PIPELINE','task','FRAME',?)
            """, id, id, "images/" + id + ".jpg", LOCAL.toString());
        db.update("""
            INSERT INTO tb_image_asset_source(asset_id,source_type,source_system,source_entity_type,source_entity_id,source_task_id)
            VALUES(?,'VISION_FRAME','VOGLANDER_VISION_RUNTIME','VISION_FRAME',?,'task')
            """, id, "frame_" + id);
    }

    private void request(String id) {
        db.update("""
            INSERT INTO tb_vision_asset_retention_request(request_id,asset_id,event_id,task_id,requested_policy,
                grace_until,status,attempt_count,fencing_token,version,update_time)
            VALUES(?,?,?,'task','EVENT_EVIDENCE',?,'PENDING',0,7,0,?)
            """, "request_" + id, id, "event_" + id, LOCAL.plusSeconds(900).toString(), LOCAL.toString());
    }

    private String asset(String id, String column) {
        var value = db.queryForMap("SELECT * FROM tb_image_asset WHERE asset_id=?", id).get(column);
        return value == null ? null : value.toString();
    }

    private String retention(String id, String column) {
        var value = db.queryForMap("SELECT * FROM tb_vision_asset_retention_request WHERE asset_id=?", id).get(column);
        return value == null ? null : value.toString();
    }

    private int count(String query) {
        return db.queryForObject(query, Integer.class);
    }
}
