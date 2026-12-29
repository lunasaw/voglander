package io.github.lunasaw.voglander.service.task;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventOutboxManager.Event;
import io.github.lunasaw.voglander.service.vision.runtime.TrustedVisionEventSink;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionRuntimeException;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Run with the actual Spring timers, a private local acknowledgement sink and the MPS predictor. */
@EnabledIfEnvironmentVariable(named = "VOG_TEST_MPS_CHAIN", matches = "true")
@SpringBootTest(classes = {ApplicationWeb.class, VisionMpsFixture.Config.class, VisionScheduledMpsChainTest.Delivery.class})
class VisionScheduledMpsChainTest extends VisionMpsFixture {
    @Autowired private ScheduledAnnotationBeanPostProcessor processor;
    @Autowired private RecordingSink sink;

    @TestConfiguration(proxyBeanMethods = false)
    static class Delivery {
        @Bean
        RecordingSink recordingSink() {
            return new RecordingSink();
        }
    }

    static final class RecordingSink implements TrustedVisionEventSink {
        private final ConcurrentMap<String, Integer> calls = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, String> accepted = new ConcurrentHashMap<>();
        private final AtomicBoolean declineOnce = new AtomicBoolean(true);

        @Override
        public boolean deliver(Event event) {
            if (!Thread.currentThread().getName().startsWith("vision-outbox-")) {
                throw new IllegalStateException("unexpected delivery thread");
            }
            calls.merge(event.transitionKey(), 1, Integer::sum);
            if (declineOnce.getAndSet(false)) return false;
            var prior = accepted.putIfAbsent(event.transitionKey(), event.imageAssetRef());
            if (prior != null && !prior.equals(event.imageAssetRef())) {
                throw new IllegalStateException("conflicting evidence for an accepted transition");
            }
            return true;
        }
    }

    @Test
    void observeScheduledDispatch() throws Exception {
        var device = prepareCamera();
        // Spring wraps scheduled Runnables. Check the registered task and its actual execution.
        var timer = processor.getScheduledTasks().stream().map(t -> t.getTask())
            .filter(t -> t.toString().contains(BusinessTaskRuntime.class.getName() + ".tick"))
            .findFirst().orElseThrow(() -> new AssertionError("BusinessTaskRuntime.tick not scheduled"));
        var beforeDispatch = Instant.now();
        var release = runPresence(device);
        verifyResult(release.releaseId(), release.planSha256());
        verifyAutomaticDelivery();
        verifyUnboundedControls(release.releaseId(), device);
        assertEquals(2, db.queryForObject("""
            SELECT COUNT(*) FROM tb_biz_task_execution WHERE lease_until IS NULL AND claim_token IS NULL
              AND state IN ('SUCCEEDED','CANCELLED')
            """, Integer.class));
        var outcome = timer.getLastExecutionOutcome();
        assertTrue(outcome.executionTime().isAfter(beforeDispatch));
        assertNull(outcome.throwable());
        System.out.println("Auto-dispatch and automatic retention succeeded without a manual tick");
        verifyRevokedAccess(release.releaseId(), device);
    }

    private void verifyAutomaticDelivery() {
        await().atMost(Duration.ofSeconds(40)).until(() -> db.queryForObject("""
            SELECT COUNT(*) FROM tb_vision_plugin_event e
            JOIN tb_vision_plugin_event_outbox o ON o.event_cursor=e.event_cursor
            JOIN tb_vision_pipeline_outbox_delivery d ON d.event_cursor=o.event_cursor
            JOIN tb_vision_asset_retention_request r ON r.event_id=e.event_id
            JOIN tb_image_asset a ON a.asset_id=r.asset_id
            WHERE d.status='DELIVERED' AND r.status='SUCCEEDED' AND a.retention_policy='EVENT_EVIDENCE'
              AND a.expires_at IS NULL AND a.status='AVAILABLE' AND e.task_id=?
            """, Integer.class, taskId) == 2);
        assertEquals(List.of(2, 1), db.queryForList(
            "SELECT attempt_count FROM tb_vision_pipeline_outbox_delivery ORDER BY event_cursor", Integer.class));
        assertEquals(2, sink.accepted.size());
        assertEquals(3, sink.calls.values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(sink.accepted.keySet(), sink.calls.keySet());
        assertEquals(new HashSet<>(sink.accepted.values()), new HashSet<>(db.queryForList(
            "SELECT asset_id FROM tb_image_asset WHERE retention_policy='EVENT_EVIDENCE'", String.class)));
        assertEquals(3, db.queryForObject(
            "SELECT COUNT(*) FROM tb_image_asset WHERE retention_policy='FRAME' AND expires_at IS NOT NULL", Integer.class));
        System.out.println("Scheduled probe accepted two transitions in three attempts, two evidence assets promoted");
    }

    private long revokeLive() {
        long id = db.queryForObject("""
            SELECT menu_id FROM tb_role_menu rm JOIN tb_menu m ON m.id=rm.menu_id
            WHERE rm.role_id=? AND m.permission='Device:Cmd:Live'
            """, Long.class, ACTOR);
        assertEquals(1, db.update("DELETE FROM tb_role_menu WHERE role_id=? AND menu_id=?", ACTOR, id));
        return id;
    }

    private void restoreLive(long id) {
        assertEquals(1, db.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(?,?)", ACTOR, id));
    }

    private void awaitBlocked(String id, String checkpoint) {
        await().atMost(Duration.ofSeconds(20)).until(() -> "FAILED".equals(tasks.getForExecution(id).getState()));
        assertEquals(1, db.queryForObject("""
            SELECT COUNT(*) FROM tb_vision_pipeline_task p JOIN tb_biz_task_execution e ON p.task_id=e.task_id
            JOIN tb_vision_pipeline_state s ON s.task_id=p.task_id
            JOIN tb_vision_pipeline_checkpoint c ON c.task_id=p.task_id
            WHERE p.task_id=? AND p.runtime_health='BLOCKED' AND p.blocked_reason='VISION_TASK_BLOCKED'
              AND e.state='FAILED' AND e.failure_code='VISION_TASK_BLOCKED' AND e.lease_until IS NULL
              AND e.claim_token IS NULL AND p.last_frame_seq=1 AND s.version=1 AND s.value_json='true'
              AND c.checkpoint_status=? AND e.attempt_count=1
            """, Integer.class, id, checkpoint));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event WHERE task_id=?", Integer.class, id));
        assertEquals(0, db.queryForObject(
            "SELECT COUNT(*) FROM tb_vision_asset_retention_request WHERE task_id=?", Integer.class, id));
    }

    private void verifyRevokedAccess(String release, JSONObject device) throws Exception {
        String deviceId = device.getString("deviceId");
        String channelId = device.getString("channelId");
        var request = new VisionPipelineTaskService.Request(release, deviceId, channelId);
        String paused = pipelines.create(ACTOR, "mps-revoke-paused", request);
        awaitFrame(paused, 1, 45);
        assertEquals("PAUSED", tasks.pause(command(paused, "PAUSE")).getState());
        long grant = revokeLive();
        awaitBlocked(paused, "COMPLETED");
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_image_asset WHERE owner_id=?", Integer.class, paused));
        assertThrows(VisionRuntimeException.class, () -> pipelines.create(ACTOR, "mps-denied-task", request));
        restoreLive(grant);
        System.out.println("Paused revocation blocked without a new frame, stable state and committed checkpoint retained");

        String held = pipelines.create(ACTOR, "mps-revoke-inflight",
            new VisionPipelineTaskService.Request(release, deviceId, channelId, INTERVAL_SECONDS, 900, 0));
        awaitFrame(held, 1, 45);
        Files.createFile(RUN.resolve("hold-next-reply"));
        switchMaterial(false);
        await().atMost(Duration.ofSeconds(45)).until(() -> Files.exists(RUN.resolve("reply-held")));
        var telemetry = Files.readAllLines(RUN.resolve("mps.jsonl")).stream().map(JSON::parseObject).toList();
        assertEquals(10, telemetry.size());
        assertTrue(telemetry.get(8).getBooleanValue("present"));
        assertFalse(telemetry.get(9).getBooleanValue("present"));
        assertEquals("mps", telemetry.get(9).getString("predictor"));
        var old = ProcessHandle.of(telemetry.get(9).getLongValue("pid")).orElseThrow();
        assertTrue(old.isAlive());
        grant = revokeLive();
        awaitBlocked(held, "FAILED");
        assertFalse(old.isAlive());
        assertFalse(Files.exists(RUN.resolve("worker.sock")));
        assertEquals(1, db.queryForObject("""
            SELECT COUNT(*) FROM tb_vision_pipeline_checkpoint WHERE task_id=? AND image_asset_id IS NULL
              AND completed_node_id IS NULL AND input_sha256 IS NULL
            """, Integer.class, held));
        restoreLive(grant);

        String recovered = pipelines.create(ACTOR, "mps-grant-restored",
            new VisionPipelineTaskService.Request(release, deviceId, channelId, 5, 900, 1));
        await().atMost(Duration.ofSeconds(60)).until(() -> "COMPLETED".equals(tasks.getForExecution(recovered).getState()));
        var all = Files.readAllLines(RUN.resolve("mps.jsonl")).stream().map(JSON::parseObject).toList();
        assertEquals(11, all.size());
        for (var frame : all) {
            assertEquals("mps", frame.getString("weights"));
            assertEquals("mps", frame.getString("predictor"));
            assertEquals("0", frame.getString("fallback"));
            assertTrue(frame.getLongValue("mpsBytes") > 0);
        }
        assertNotEquals(telemetry.get(0).getLong("pid"), all.get(10).getLong("pid"));
        assertFalse(all.get(10).getBooleanValue("present"));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event", Integer.class));
        assertEquals(2, db.queryForObject(
            "SELECT COUNT(*) FROM tb_vision_pipeline_outbox_delivery WHERE status='DELIVERED'", Integer.class));
        assertEquals(1, registry.getRef(streamId));
        System.out.println("Held absent prediction rejected on live revocation, grant restored, new MPS worker succeeded");
    }
}
