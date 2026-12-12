package io.github.lunasaw.voglander.service.image;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionConfigManager;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;

class ImageCollectionManualRetryTest extends BaseAsyncTest {
    @Autowired private JdbcTemplate db;
    @Autowired private BizTaskManager tasks;
    @Autowired private BizTaskExecutionManager executions;
    @Autowired private ImageCollectionConfigManager configs;
    @Autowired private BizTaskCreateService service;

    private final String uid = UUID.randomUUID().toString().replace("-", "");
    private final String original = "original_" + uid;
    private final String key = "retry_" + uid;
    private final BizTaskAccessScopeDTO scope = BizTaskAccessScopeDTO.owner("USER", uid);
    private final JSONObject payload = JSONObject.of("payloadVersion", 1, "deviceId", uid,
        "channelId", "channel", "collectionMode", "ONCE");

    @BeforeEach
    void seed() {
        seedTask(original);
    }

    private void seedTask(String id) {
        db.update("""
            INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,last_execution_id,completed_time,
                planned_count,failed_count,payload,payload_version,owner_type,owner_id,biz_key,subject_type,subject_id)
            VALUES (?,'IMAGE_COLLECTION','Synthetic','ONCE','FAILED',?,CURRENT_TIMESTAMP,1,1,?,1,'USER',?,?,'CAMERA',?)
            """, id, "exec_" + id, payload.toJSONString(), uid, "camera:" + uid, uid);
        db.update("""
            INSERT INTO tb_biz_task_execution(execution_id,task_id,planned_at,state,attempt_count,max_attempts,
                started_at,finished_at,failure_code,retryable)
            VALUES (?,?,CURRENT_TIMESTAMP,'FAILED',3,3,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'CAPTURE_FAILED',1)
            """, "exec_" + id, id);
        var options = new JSONObject(payload);
        options.put("regionLineage", List.of("110000", "110100", "110101"));
        options.put("regionVersion", uid);
        options.put("regionCode", "110101");
        options.put("regionPath", List.of(JSONObject.of("label", "Synthetic region")));
        db.update("""
            INSERT INTO tb_image_collection_config(task_id,device_id,channel_id,device_name_snapshot,
                channel_name_snapshot,retention_policy,capture_options,version)
            VALUES (?,?,'channel','Old camera','Old channel','PERMANENT',?,8)
            """, id, uid, options.toJSONString());
        for (String code : List.of("110000", "110100", "110101")) {
            db.update("INSERT INTO tb_image_collection_region_scope(task_id,region_version,region_code) VALUES (?,?,?)",
                id, uid, code);
        }
    }

    @AfterEach
    void cleanup() {
        db.execute("DROP TRIGGER IF EXISTS block_" + uid);
        db.update("DELETE FROM tb_image_collection_region_scope WHERE region_version=?", uid);
        db.update("DELETE FROM tb_image_collection_config WHERE device_id=?", uid);
        String owned = " WHERE task_id IN (SELECT task_id FROM tb_biz_task WHERE owner_id=?)";
        db.update("DELETE FROM tb_biz_task_event" + owned, uid);
        db.update("DELETE FROM tb_biz_task_execution" + owned, uid);
        db.update("DELETE FROM tb_biz_task WHERE owner_id=?", uid);
    }

    @Test
    void retriesFromSafeViewWithIndependentSnapshotAndStableOrigin() {
        BizTaskDTO retry = retry(original, key);
        assertNull(retry.getPayload());
        assertEquals(retry.getTaskId(), retry(original, key).getTaskId());
        assertNotEquals(retry.getTaskId(), retry(original, "other_" + uid).getTaskId());
        assertEquals("ONCE", retry.getTaskMode());
        assertEquals(original, retry.getOriginTaskId());
        assertEquals("exec_" + original, retry.getOriginExecutionId());
        assertEquals(payload, JSON.parseObject(db.queryForObject("SELECT payload FROM tb_biz_task WHERE task_id=?",
            String.class, retry.getTaskId())));
        var source = configs.getByTaskId(original);
        var copy = configs.getByTaskId(retry.getTaskId());
        assertNotEquals(source.getId(), copy.getId());
        assertEquals(8, source.getVersion());
        assertEquals(0, copy.getVersion());
        assertEquals(source.getDeviceId(), copy.getDeviceId());
        assertEquals(source.getChannelId(), copy.getChannelId());
        assertEquals(source.getDeviceNameSnapshot(), copy.getDeviceNameSnapshot());
        assertEquals(source.getChannelNameSnapshot(), copy.getChannelNameSnapshot());
        assertEquals(source.getRetentionPolicy(), copy.getRetentionPolicy());
        assertEquals(source.getCaptureOptions(), copy.getCaptureOptions());
        assertEquals(List.of("110000", "110100", "110101"), db.queryForList(
            "SELECT region_code FROM tb_image_collection_region_scope WHERE task_id=? ORDER BY region_code",
            String.class, retry.getTaskId()));
        assertEquals("PENDING", db.queryForObject("SELECT state FROM tb_biz_task_execution WHERE task_id=?",
            String.class, retry.getTaskId()));
        assertEquals("FAILED", tasks.getByTaskId(original, scope).getState());
        assertEquals("FAILED", executions.getByExecutionId("exec_" + original, scope).getState());
        assertFacts(3);
    }

    @Test
    void sameKeyConcurrentRetriesCommitOneTaskExecutionAndSnapshot() throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<String> attempt = () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return retry(original, key).getTaskId();
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(attempt);
            var right = pool.submit(attempt);
            assertEquals(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertFacts(2);
    }

    @Test
    void keyCannotBeReusedForAnotherOrigin() {
        seedTask("other_" + uid);
        retry(original, key);
        var error = assertThrows(ServiceException.class, () -> retry("other_" + uid, key));
        assertEquals(ServiceExceptionEnum.IDEMPOTENCY_KEY_REUSED.getCode(), error.getCode());
        assertFacts(3);
    }

    @Test
    void regionScopeWriteFailureRollsBackWholeRetry() {
        db.execute("CREATE TRIGGER block_" + uid + " BEFORE INSERT ON tb_image_collection_region_scope "
            + "WHEN NEW.region_version='" + uid + "' AND NEW.region_code='110101' BEGIN SELECT RAISE(ABORT,'blocked'); END");
        assertThrows(DataAccessException.class, () -> retry(original, key));
        assertFacts(1);
        db.execute("DROP TRIGGER block_" + uid);
        retry(original, key);
        assertFacts(2);
    }

    @Test
    void missingWinnerConfigIsNotSilentlyRepaired() {
        String winner = retry(original, key).getTaskId();
        db.update("DELETE FROM tb_image_collection_config WHERE task_id=?", winner);
        assertRejected();
        assertNull(configs.getByTaskId(winner));
        assertEquals(2, countTasks());
    }

    @Test
    void missingMalformedOrMismatchedSourceCannotCreateNewFacts() {
        var options = configs.getByTaskId(original).getCaptureOptions();
        options.put("regionRuleId", "unexpected");
        db.update("UPDATE tb_image_collection_config SET capture_options=? WHERE task_id=?", options.toJSONString(), original);
        assertRejected();
        db.update("UPDATE tb_image_collection_config SET capture_options='{' WHERE task_id=?", original);
        assertRejected();
        db.update("UPDATE tb_image_collection_config SET capture_options=?,channel_id='other' WHERE task_id=?",
            payload.toJSONString(), original);
        assertRejected();
        db.update("DELETE FROM tb_image_collection_config WHERE task_id=?", original);
        assertRejected();
        assertEquals(1, countTasks());
    }

    @Test
    void manualRetryCannotForgeOrDropARegionRuleDispatchSlot() {
        payload.put("regionRuleId", "rule");
        db.update("UPDATE tb_biz_task SET payload=? WHERE task_id=?", payload.toJSONString(), original);
        assertRejected();
        var options = configs.getByTaskId(original).getCaptureOptions();
        for (String rule : List.of("other", "rule")) {
            options.put("regionRuleId", rule);
            db.update("UPDATE tb_image_collection_config SET capture_options=? WHERE task_id=?", options.toJSONString(), original);
            assertRejected();
        }
        assertFacts(1);
    }

    @Test
    void scopedReadRejectsDifferentOwnerAndCorruptOriginalWithoutWriting() {
        var wrongScope = BizTaskAccessScopeDTO.owner("USER", "other");
        var task = tasks.getByTaskId(original, scope);
        var execution = executions.getByExecutionId("exec_" + original, scope);
        assertNull(tasks.getForManualRetry(original, wrongScope));
        assertThrows(ServiceException.class, () -> service.manualRetry(task, execution, key, wrongScope));
        db.update("UPDATE tb_biz_task SET payload='{' WHERE task_id=?", original);
        assertRejected();
        assertFacts(1);
    }

    @Test
    void replayRejectsMissingRegionAssociationWithoutRepair() {
        String winner = retry(original, key).getTaskId();
        db.update("DELETE FROM tb_image_collection_region_scope WHERE task_id=? AND region_code='110101'", winner);
        assertRejected();
        assertEquals(2, configs.getRegionScope(winner, uid).size());
        assertEquals(2, countTasks());
    }

    private BizTaskDTO retry(String id, String retryKey) {
        var task = tasks.getByTaskId(id, scope);
        assertNull(task.getPayload());
        var execution = executions.getByExecutionId("exec_" + id, scope);
        return service.manualRetry(task, execution, retryKey, scope);
    }

    private void assertRejected() {
        var error = assertThrows(ServiceException.class, () -> retry(original, key));
        assertEquals(ServiceExceptionEnum.TASK_RETRY_NOT_ALLOWED.getCode(), error.getCode());
    }

    private int countTasks() {
        return db.queryForObject("SELECT COUNT(*) FROM tb_biz_task WHERE owner_id=?", Integer.class, uid);
    }

    private void assertFacts(int expected) {
        assertEquals(expected, countTasks());
        assertEquals(expected, db.queryForObject("SELECT COUNT(*) FROM tb_biz_task_execution WHERE task_id IN "
            + "(SELECT task_id FROM tb_biz_task WHERE owner_id=?)", Integer.class, uid));
        assertEquals(expected, db.queryForObject("SELECT COUNT(*) FROM tb_image_collection_config WHERE device_id=?",
            Integer.class, uid));
        assertEquals(expected * 3, db.queryForObject(
            "SELECT COUNT(*) FROM tb_image_collection_region_scope WHERE region_version=?", Integer.class, uid));
    }
}
