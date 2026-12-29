package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineRuntimeContext;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationCommand;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationValidationException;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** Starts the production switches and checks the actual SQLite bootstrap, without launching Python. */
@TestPropertySource(properties = {
    "voglander.vision-runtime.enabled=true", "voglander.vision-runtime.python.enabled=true",
    "voglander.task.runtime-enabled=false",
    "voglander.vision-runtime.python.bundle-sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "voglander.vision-runtime.python.manifest-sha256=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "voglander.vision-runtime.python.model-asset-sha256=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
})
class VisionPipelineRuntimeTest extends BaseTest {
    private static final String REVOKE_LIVE = """
        DELETE FROM tb_role_menu WHERE role_id=17 AND menu_id IN
            (SELECT id FROM tb_menu WHERE permission='Device:Cmd:Live')
        """;
    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"presence","revision":1,
         "displayName":"Presence","entryNode":"snap","exitNodes":["publishEvent"],
         "nodes":[{"id":"publishEvent","kind":"event.reporter"},{"id":"person","kind":"yolo.person"},
         {"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
         {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
         {"from":"person","to":"publishEvent","fromPort":"result","toPort":"result"}]}
        """;
    @Autowired private VisionPipelineTaskService pipelines;
    @Autowired private VisionReleaseService releases;
    @Autowired private VisionPipelineExecutionManager executions;
    @Autowired private VisionPipelineStateManager states;
    @Autowired private BizTaskExecutionMapper claims;
    @Autowired private BizTaskExecutionManager executionManager;
    @Autowired private BizTaskCompletionManager completions;
    @MockitoBean private UserManager users;
    @MockitoBean private DeviceManager devices;
    @MockitoBean private DeviceChannelManager channels;

    // Seed once because the outbox rollback test runs outside the test transaction.
    @BeforeAll
    static void seedCameraAccess(@Autowired JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO tb_user(id,username,password) VALUES (17,'vision-observer',?)", UUID.randomUUID().toString());
        jdbc.update("INSERT INTO tb_role(id,role_name) VALUES (17,'vision-capture')");
        jdbc.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (17,17)");
        assertEquals(3, jdbc.update("""
            INSERT INTO tb_role_menu(role_id,menu_id)
            SELECT 17,min(id) FROM tb_menu WHERE status=1 AND permission IN
                ('Device:Device:Query','Device:Cmd:Live',?) GROUP BY permission
            """, ImageConstant.PERMISSION_COLLECTION_CREATE));
        jdbc.update("""
            INSERT INTO tb_device(device_id,name,status,ip,port,server_ip)
            VALUES ('front','Front',1,'127.0.0.1',5060,'127.0.0.1')
            """);
        jdbc.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES ('front','door',1,'Door')");
    }

    @BeforeEach
    void camera() {
        var device = new DeviceDTO();
        device.setDeviceId("front");
        device.setStatus(1);
        var channel = new DeviceChannelDTO();
        channel.setDeviceId("front");
        channel.setChannelId("door");
        channel.setStatus(1);
        when(devices.getByDeviceId("front")).thenReturn(device);
        when(channels.getDtoByDeviceId("front", "door")).thenReturn(channel);
        when(users.hasEnabledUserGrant(eq(17L), anyString())).thenReturn(true);
    }

    @Test
    void publishesPinsAndCreatesOnlyOneDurableExecutionOnReplay() {
        var release = releases.publish(17, 0, GRAPH);
        var request = new VisionPipelineTaskService.Request(release.releaseId(), "front", "door");
        var id = pipelines.create(17, "vision-create-replay-01", request);
        assertEquals(id, pipelines.create(17, "vision-create-replay-01", request));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_biz_task_execution WHERE task_id=? AND state='PENDING'",
            Integer.class, id));
        var task = jdbc.queryForMap("SELECT * FROM tb_vision_pipeline_task WHERE task_id=?", id);
        assertEquals(release.planSha256(), task.get("plan_sha256"));
        assertEquals(0L, ((Number) task.get("fencing_token")).longValue());
        var payload = JSON.parseObject(jdbc.queryForObject("SELECT payload FROM tb_biz_task WHERE task_id=?", String.class, id));
        assertEquals("a".repeat(64), payload.getJSONObject("plugin").getString("bundleSha256"));
        assertEquals("c".repeat(64), payload.getJSONObject("plugin").getString("modelAssetSha256"));
        assertThrows(OrchestrationValidationException.class, () -> releases.publish(17, 0, GRAPH));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional(
        propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void outboxAbortRollsBackStateEventAndEvidenceAndTheSameFrameCanBeRetried() {
        // Leave the test transaction so the production state port owns commit and rollback.
        var claim = claim(GRAPH.replace("\"presence\"", "\"rollback\""), "vision-rollback-01");
        executions.start(claim);
        asset(claim, "rb_baseline");
        asset(claim, "rb_change");
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(claim, "rb_baseline", false, 0).status());
        jdbc.execute("""
            CREATE TRIGGER vision_reject_outbox BEFORE INSERT ON tb_vision_plugin_event_outbox
            BEGIN SELECT RAISE(ABORT, 'outbox unavailable'); END
            """);
        try {
            assertThrows(org.springframework.dao.DataAccessException.class, () -> apply(claim, "rb_change", true, 1));
        } finally {
            jdbc.execute("DROP TRIGGER vision_reject_outbox");
        }
        assertEquals(1L, states.current(claim.taskId(), "publishEvent", "personPresence").version());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event WHERE task_id=?",
            Integer.class, claim.taskId()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_asset_retention_request WHERE task_id=?",
            Integer.class, claim.taskId()));
        assertEquals(VisionStateMutationResult.Status.CHANGED, apply(claim, "rb_change", true, 1).status());
        assertEquals(2L, states.current(claim.taskId(), "publishEvent", "personPresence").version());
    }

    @Test
    void revokedLiveGrantCannotPublishAnInFlightChangeUnderAValidClaim() {
        var active = inFlightChange();
        var baseline = states.current(active.taskId(), "publishEvent", "personPresence");
        assertEquals(1L, baseline.version());
        var facts = publishedFacts();
        assertEquals(1, jdbc.update(REVOKE_LIVE));

        // No heartbeat in between: the state port must reject the reply independently.
        var result = apply(active, "inflight", true, 1);
        assertAll(
            () -> assertEquals(VisionStateMutationResult.Status.REJECTED, result.status()),
            () -> assertEquals("TASK_BLOCKED", result.errorCode().name()),
            () -> assertEquals(baseline, states.current(active.taskId(), "publishEvent", "personPresence")),
            () -> assertEquals(facts, publishedFacts()));
    }

    private Map<String, ?> publishedFacts() {
        return Map.of(
            "events", jdbc.queryForList("SELECT * FROM tb_vision_plugin_event ORDER BY event_cursor"),
            "outbox", jdbc.queryForList("SELECT * FROM tb_vision_plugin_event_outbox ORDER BY event_cursor"),
            "delivery", jdbc.queryForList("SELECT * FROM tb_vision_pipeline_outbox_delivery ORDER BY event_cursor"),
            "retention", jdbc.queryForList("SELECT * FROM tb_vision_asset_retention_request ORDER BY request_id"),
            "transitions", jdbc.queryForList("SELECT * FROM tb_vision_pipeline_transition ORDER BY transition_key"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        REVOKE_LIVE,
        "UPDATE tb_device_channel SET status=0 WHERE device_id='front' AND channel_id='door'",
        "DELETE FROM tb_device WHERE device_id='front'",
        "UPDATE tb_user SET status=0 WHERE id=17"
    })
    void inFlightFrameCannotRenewAfterAccessLoss(String invalidate) {
        assertRenewalStopsAfter(inFlightChange(), invalidate);
    }

    @Test
    void pausedPipelineCannotRenewAfterLiveGrantRevocation() {
        var active = claim();
        executions.start(active);
        assertEquals(1, jdbc.update("UPDATE tb_biz_task SET state='PAUSED' WHERE task_id=?", active.taskId()));
        assertRenewalStopsAfter(active, REVOKE_LIVE);
    }

    @Test
    void revocationRetiresOnlyThePendingFrameWithoutCountingAnotherObservation() {
        var active = inFlightChange();
        var before = publishedFacts();
        assertEquals(1, jdbc.update(REVOKE_LIVE));
        assertTrue(executions.accessRevoked(active));
        executions.finish(active, null, "VISION_TASK_BLOCKED", true);
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM tb_vision_pipeline_task p JOIN tb_vision_pipeline_checkpoint c ON c.task_id=p.task_id
            WHERE p.task_id=? AND p.runtime_health='BLOCKED' AND p.blocked_reason='VISION_TASK_BLOCKED'
              AND p.last_frame_seq=1 AND p.consecutive_invalid_frames=0
              AND c.checkpoint_status='FAILED' AND c.image_asset_id IS NULL
              AND c.completed_node_id IS NULL AND c.input_sha256 IS NULL
            """, Integer.class, active.taskId()));
        assertEquals(before, publishedFacts());
    }

    @Test
    void revokedCameraCannotCheckpointAnAssetOrUseTheGenericLeaseUpdate() {
        var active = claim();
        var session = executions.start(active);
        asset(active, "denied");
        assertEquals(1, jdbc.update("UPDATE tb_device SET status=0 WHERE device_id='front'"));
        var now = LocalDateTime.now();
        assertEquals(0, claims.heartbeat(active.executionId(), active.token(), now, now.plusMinutes(3)));
        assertThrows(VisionPipelineExecutionManager.AccessRevoked.class,
            () -> executions.ready(active, "denied", "asset", "asset_denied", session.binding().planSha()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_pipeline_checkpoint WHERE task_id=?",
            Integer.class, active.taskId()));
    }

    private Claim inFlightChange() {
        var active = claim(GRAPH, "vision-inflight-01", 2);
        var session = executions.start(active);
        asset(active, "baseline");
        executions.ready(active, "baseline", "asset", "asset_baseline", session.binding().planSha());
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(active, "baseline", false, 0).status());
        executions.finish(active, "baseline", null, false);
        asset(active, "inflight");
        executions.ready(active, "inflight", "asset", "asset_inflight", session.binding().planSha());
        return active;
    }

    private void assertRenewalStopsAfter(Claim active, String invalidate) {
        var initial = leaseUntil(active);
        assertTrue(heartbeat(active, 3));
        var renewed = leaseUntil(active);
        assertNotEquals(initial, renewed);
        assertEquals(1, jdbc.update(invalidate));
        boolean accepted = heartbeat(active, 4);
        assertAll(() -> assertFalse(accepted), () -> assertEquals(renewed, leaseUntil(active)));
    }

    private String leaseUntil(Claim active) {
        return jdbc.queryForObject("SELECT lease_until FROM tb_biz_task_execution WHERE execution_id=?",
            String.class, active.executionId());
    }

    private boolean heartbeat(Claim active, int minutes) {
        var now = LocalDateTime.now();
        var command = new BizTaskExecutionDTO();
        command.setExecutionId(active.executionId());
        command.setClaimToken(active.token());
        command.setHeartbeatAt(now);
        command.setUpdateTime(now);
        command.setLeaseUntil(now.plusMinutes(minutes));
        return executionManager.heartbeat(command);
    }

    @Test
    void expiredPipelineCannotReviveItselfOrStoreAnotherCheckpoint() {
        var first = claim();
        executions.start(first);
        var now = LocalDateTime.now();
        jdbc.update("UPDATE tb_biz_task_execution SET lease_until=? WHERE execution_id=?",
            now.minusSeconds(2).toString(), first.executionId());
        assertEquals(0, claims.heartbeat(first.executionId(), first.token(), now, now.plusMinutes(1)));
        assertEquals(VisionStateMutationResult.Status.REJECTED, apply(first, "delayed", true, 0).status());
        assertThrows(VisionPipelineExecutionManager.LostClaim.class,
            () -> executions.ready(first, "delayed", "asset", "asset_delayed", "a".repeat(64)));
    }

    @Test
    void stateStoreRejectsUnclaimedWritesAndAStaleClockCannotResurrectAnExpiredLease() {
        var first = claim();
        executions.start(first);
        asset(first, "stale");
        var old = java.time.Instant.now().minusSeconds(60);
        var command = VisionStateMutationCommand.person(first.taskId(), "publishEvent", "stale", true, 0,
            first.attempt(), "asset_stale", old);
        assertThrows(IllegalArgumentException.class, () -> states.apply(command, null));
        jdbc.update("UPDATE tb_biz_task_execution SET lease_until=? WHERE execution_id=?",
            LocalDateTime.now().minusSeconds(5), first.executionId());
        var delayed = new VisionPipelineRuntimeContext("default", first.executionId(),
            first.attempt(), "stale", first.token(), first.scheduleVersion(), old);
        assertEquals(VisionStateMutationResult.Status.REJECTED, states.apply(command, delayed).status());
        assertEquals(0L, states.current(first.taskId(), "publishEvent", "personPresence").version());
    }

    @Test
    void takeoverCannotReissueAnImageGrantForAnAssetNoLongerOwnedByThePipeline() {
        var first = claim();
        var session = executions.start(first);
        asset(first, "moved");
        executions.ready(first, "moved", "asset", "asset_moved", session.binding().planSha());
        jdbc.update("UPDATE tb_image_asset SET owner_id='different_task' WHERE asset_id='asset_moved'");
        jdbc.update("UPDATE tb_biz_task_execution SET state='RETRY_WAIT', claim_token=NULL, lease_until=NULL WHERE execution_id=?",
            first.executionId());
        var now = LocalDateTime.now();
        assertEquals(1, claims.claim(first.executionId(), 1, "second", "worker2", now, now.plusMinutes(2)));
        var second = new Claim(first.taskId(), first.executionId(), 2, 1, "second");
        org.junit.jupiter.api.Assertions.assertNull(executions.start(second).recovery());
        assertEquals(VisionStateMutationResult.Status.REJECTED, apply(second, "moved", true, 0).status());
    }

    @Test
    void onlyActiveClaimCanPublishAndRecoverTheLatestFrame() {
        var first = claim();
        var session = executions.start(first);
        assertEquals("front", session.binding().device());
        asset(first, "frame1");
        executions.ready(first, "frame1", "asset", "asset_frame1", session.binding().planSha());
        assertEquals("asset_frame1", jdbc.queryForObject("SELECT latest_asset_id FROM tb_vision_pipeline_task WHERE task_id=?",
            String.class, first.taskId()));
        jdbc.update("UPDATE tb_biz_task_execution SET state='RETRY_WAIT', claim_token=NULL, lease_until=NULL WHERE execution_id=?",
            first.executionId());
        var now = LocalDateTime.now();
        assertEquals(1, claims.claim(first.executionId(), 1, "second", "worker2", now, now.plusMinutes(2)));
        var second = new Claim(first.taskId(), first.executionId(), 2, 1, "second");
        var resumed = executions.start(second);
        assertEquals("frame1", resumed.recovery().frameId());
        assertEquals("asset_frame1", resumed.recovery().assetId());
        assertEquals(VisionStateMutationResult.Status.REJECTED, apply(first, "frame1", true, 0).status());
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(second, "frame1", true, 0).status());
        executions.finish(second, "frame1", null, false);
        assertEquals("COMPLETED", jdbc.queryForObject("SELECT checkpoint_status FROM tb_vision_pipeline_checkpoint WHERE task_id=?",
            String.class, first.taskId()));
        assertThrows(VisionPipelineExecutionManager.LostClaim.class, () -> executions.finish(first, "frame1", "STALE", false));
    }

    @Test
    void failedFramesKeepTheBaselineAndTransitionEvidenceIsIdempotent() {
        var first = claim();
        executions.start(first);
        asset(first, "one");
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(first, "one", true, 0).status());
        executions.finish(first, "missing", "VISION_PYTHON_WORKER_TIMEOUT", false);
        assertEquals("DEGRADED", health(first));
        asset(first, "two");
        assertEquals(VisionStateMutationResult.Status.UNCHANGED, apply(first, "two", true, 1).status());
        asset(first, "three");
        assertEquals(VisionStateMutationResult.Status.CHANGED, apply(first, "three", false, 1).status());
        assertEquals(VisionStateMutationResult.Status.DUPLICATE, apply(first, "three", false, 1).status());
        assertEquals(VisionStateMutationResult.Status.REJECTED, apply(first, "three", true, 1).status());
        executions.finish(first, "three", null, false);
        assertEquals("HEALTHY", health(first));
        assertEquals(1, jdbc.queryForObject("""
            SELECT count(*) FROM tb_vision_plugin_event e
            JOIN tb_vision_plugin_event_outbox o ON e.event_cursor=o.event_cursor
            JOIN tb_vision_asset_retention_request r ON e.event_id=r.event_id AND r.asset_id='asset_three'
            WHERE e.task_id=?
            """, Integer.class, first.taskId()));
    }

    @Test
    void cancellingAnInFlightInferenceRetiresOnlyItsRecoverableCheckpoint() {
        var active = claim();
        var session = executions.start(active);
        asset(active, "inflight");
        executions.ready(active, "inflight", "asset", "asset_inflight", session.binding().planSha());
        cancel(active);
        assertEquals(1, jdbc.queryForObject("""
            SELECT count(*) FROM tb_vision_pipeline_checkpoint c
            JOIN tb_biz_task_execution e ON c.execution_id=e.execution_id
            WHERE c.task_id=? AND c.checkpoint_status='CANCELLED' AND c.image_asset_id IS NULL
                AND c.completed_node_id IS NULL AND c.input_sha256 IS NULL AND e.state='CANCELLED'
                AND e.claim_token IS NULL AND e.lease_until IS NULL
            """, Integer.class, active.taskId()));
        assertEquals(1, jdbc.queryForObject("""
            SELECT count(*) FROM tb_image_asset WHERE asset_id='asset_inflight' AND retention_policy='FRAME'
            """, Integer.class));
        assertThrows(VisionPipelineExecutionManager.LostClaim.class,
            () -> executions.finish(active, "inflight", null, false));
    }

    @Test
    void cancellationBetweenFramesKeepsTheCommittedCheckpoint() {
        var active = claim();
        var session = executions.start(active);
        asset(active, "done");
        executions.ready(active, "done", "asset", "asset_done", session.binding().planSha());
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(active, "done", true, 0).status());
        executions.finish(active, "done", null, false);
        cancel(active);
        assertEquals(1, jdbc.queryForObject("""
            SELECT count(*) FROM tb_vision_pipeline_checkpoint WHERE task_id=?
                AND checkpoint_status='COMPLETED' AND image_asset_id='asset_done'
            """, Integer.class, active.taskId()));
        assertEquals(1L, states.current(active.taskId(), "publishEvent", "personPresence").version());
    }

    private void cancel(Claim active) {
        assertEquals(1, jdbc.update("UPDATE tb_biz_task SET state='CANCELLING' WHERE task_id=?", active.taskId()));
        var command = new BizTaskExecutionDTO();
        command.setExecutionId(active.executionId());
        command.setTaskId(active.taskId());
        command.setClaimToken(active.token());
        command.setAttemptCount(active.attempt());
        command.setScheduleVersion(Math.toIntExact(active.scheduleVersion()));
        var result = completions.completeCancellableCancellation(command, "worker1", LocalDateTime.now());
        assertEquals("CANCELLED", result.getState());
    }

    private Claim claim() {
        return claim(GRAPH, "vision-claim-test-01");
    }

    private Claim claim(String graph, String key) {
        return claim(graph, key, 1);
    }

    private Claim claim(String graph, String key, int maxFrames) {
        var release = releases.publish(17, 0, graph);
        var id = pipelines.create(17, key, new VisionPipelineTaskService.Request(
            release.releaseId(), "front", "door", 5, 900, maxFrames));
        var execution = jdbc.queryForObject("SELECT execution_id FROM tb_biz_task_execution WHERE task_id=?", String.class, id);
        var now = LocalDateTime.now();
        assertEquals(1, claims.claim(execution, 0, "first", "worker1", now, now.plusMinutes(2)));
        return new Claim(id, execution, 1, 1, "first");
    }

    private String health(Claim claim) {
        return jdbc.queryForObject("SELECT runtime_health FROM tb_vision_pipeline_task WHERE task_id=?", String.class, claim.taskId());
    }

    private VisionStateMutationResult apply(Claim claim, String frame, boolean present, long version) {
        var now = java.time.Instant.now();
        var command = VisionStateMutationCommand.person(claim.taskId(), "publishEvent", frame, present, version,
            claim.attempt(), "asset_" + frame, now);
        return states.apply(command, new VisionPipelineRuntimeContext("default", claim.executionId(),
            claim.attempt(), frame, claim.token(), claim.scheduleVersion(), now));
    }

    private void asset(Claim claim, String frame) {
        jdbc.update("""
            INSERT INTO tb_image_asset(asset_id,asset_name,storage_provider,storage_key,content_type,image_format,file_size,
                width,height,checksum,captured_at,ingested_at,owner_type,owner_id,retention_policy)
            VALUES(?,?,'LOCAL',?,'image/jpeg','JPEG',100,10,10,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'VISION_PIPELINE',?,'FRAME')
            """, "asset_" + frame, frame, frame, "d".repeat(64), claim.taskId());
        jdbc.update("""
            INSERT INTO tb_image_asset_source(asset_id,source_type,source_system,source_entity_type,source_entity_id,source_task_id)
            VALUES(?,'VISION_FRAME','TEST','VISION_FRAME',?,?)
            """, "asset_" + frame, frame, claim.taskId());
    }

    @Test
    void failsClosedAfterPermissionLossOrRevocation() {
        var release = releases.publish(17, 0, GRAPH);
        var request = new VisionPipelineTaskService.Request(release.releaseId(), "front", "door");
        when(users.hasEnabledUserGrant(17L, "Device:Cmd:Live")).thenReturn(false);
        assertThrows(VisionRuntimeException.class, () -> pipelines.create(17, "vision-forbidden-001", request));
        when(users.hasEnabledUserGrant(17L, "Device:Cmd:Live")).thenReturn(true);
        jdbc.update("UPDATE tb_vision_orchestration_revision SET state='REVOKED' WHERE revision_id=?", release.releaseId());
        assertThrows(VisionRuntimeException.class, () -> pipelines.create(17, "vision-revoked-00001", request));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_pipeline_task WHERE release_id=?",
            Integer.class, release.releaseId()));
    }
    @Autowired private LongTaskHandlerRegistry handlers;
    @Autowired private List<VisionNodeExecutor> nodes;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void startsWithAllFourRealExecutorsAndRequiredTables() {
        assertInstanceOf(VisionPipelineTaskHandler.class, handlers.require("VISION_PIPELINE", 1));
        assertEquals(List.of("event.reporter", "image.asset.store", "yolo.person", "zlm.getSnap"),
            nodes.stream().map(VisionNodeExecutor::kind).sorted().toList());
        for (String table : List.of("plugin_event_sequence", "plugin_event", "plugin_event_outbox",
            "pipeline_outbox_delivery", "pipeline_task", "pipeline_checkpoint", "pipeline_state",
            "pipeline_transition", "asset_retention_request", "orchestration", "orchestration_revision", "plugin_contract")) {
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?",
                Integer.class, "tb_vision_" + table), table);
        }
    }
}
