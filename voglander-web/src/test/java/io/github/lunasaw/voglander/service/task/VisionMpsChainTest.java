package io.github.lunasaw.voglander.service.task;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Freeze background jobs here so pending delivery and retention can be inspected before consumption. */
@EnabledIfEnvironmentVariable(named = "VOG_TEST_MPS_CHAIN", matches = "true")
@SpringBootTest(classes = {ApplicationWeb.class, VisionMpsFixture.Config.class, VisionMpsChainTest.ControlledScans.class})
class VisionMpsChainTest extends VisionMpsFixture {
    @Autowired private BusinessTaskRuntime runtime;

    @TestConfiguration(proxyBeanMethods = false)
    static class ControlledScans {
        @Bean
        static BeanDefinitionRegistryPostProcessor disableTimers() {
            return registry -> registry.removeBeanDefinition(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME);
        }
    }

    @Override
    String initialExecutionId() {
        return db.queryForObject("""
            SELECT execution_id FROM tb_biz_task_execution WHERE task_id=? AND state='PENDING' AND attempt_count=0
            """, String.class, taskId);
    }

    @Override
    void requestScan() {
        runtime.tick();
    }

    @Test
    void continuousPresenceOnMps() throws Exception {
        var device = prepareCamera();
        var release = runPresence(device);
        verifyEvidence(verifyResult(release.releaseId(), release.planSha256()));
        verifyUnboundedControls(release.releaseId(), device);
        verifyCancellationDuringReply(release.releaseId(), device);
    }

    private void verifyCancellationDuringReply(String release, JSONObject device) throws Exception {
        var request = new VisionPipelineTaskService.Request(release, device.getString("deviceId"),
            device.getString("channelId"), 5, 900, 1);
        String blocked = pipelines.create(ACTOR, "mps-held-reply", request);
        Files.createFile(RUN.resolve("hold-next-reply"));
        runtime.tick();
        // This marker is created by the private profiler only after a real MPS prediction.
        await().atMost(Duration.ofSeconds(45)).until(() -> Files.exists(RUN.resolve("reply-held")));
        var telemetry = Files.readAllLines(RUN.resolve("mps.jsonl")).stream().map(JSON::parseObject).toList();
        assertEquals(EXPECTED.size() + 3, telemetry.size());
        var held = telemetry.get(telemetry.size() - 1);
        assertEquals(telemetry.get(0).getLong("pid"), held.getLong("pid"));
        assertEquals("mps", held.getString("predictor"));
        assertEquals("mps", held.getString("weights"));
        assertTrue(held.getBooleanValue("present"));
        var oldWorker = ProcessHandle.of(held.getLongValue("pid")).orElseThrow();
        assertTrue(oldWorker.isAlive());
        assertEquals("CANCELLING", tasks.cancel(command(blocked, "CANCEL")).getState());
        await().atMost(Duration.ofSeconds(12)).until(() -> "CANCELLED".equals(tasks.getForExecution(blocked).getState()));
        assertFalse(oldWorker.isAlive());
        assertFalse(Files.exists(RUN.resolve("worker.sock")));
        assertEquals(1, db.queryForObject("""
            SELECT COUNT(*) FROM tb_vision_pipeline_task p JOIN tb_biz_task_execution e ON e.task_id=p.task_id
            JOIN tb_vision_pipeline_checkpoint c ON c.execution_id=e.execution_id AND c.task_id=e.task_id
            WHERE p.task_id=? AND p.last_frame_seq=0 AND p.latest_asset_id=? AND e.state='CANCELLED'
              AND c.checkpoint_status='CANCELLED' AND c.image_asset_id IS NULL AND c.input_sha256 IS NULL
              AND c.completed_node_id IS NULL
              AND e.lease_until IS NULL AND e.claim_token IS NULL
            """, Integer.class, blocked, held.getString("asset")));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_pipeline_state WHERE task_id=?", Integer.class, blocked));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event WHERE task_id=?", Integer.class, blocked));

        String next = pipelines.create(ACTOR, "mps-after-cancel", request);
        runtime.tick();
        await().atMost(Duration.ofSeconds(60)).until(() -> "COMPLETED".equals(tasks.getForExecution(next).getState()));
        var replies = Files.readAllLines(RUN.resolve("mps.jsonl")).stream().map(JSON::parseObject).toList();
        assertEquals(telemetry.size() + 1, replies.size());
        var replacement = replies.get(replies.size() - 1);
        assertNotEquals(held.getLong("pid"), replacement.getLong("pid"));
        assertEquals("mps", replacement.getString("weights"));
        assertEquals("mps", replacement.getString("predictor"));
        assertEquals("0", replacement.getString("fallback"));
        assertTrue(replacement.getLongValue("mpsBytes") > 0);
        assertTrue(replacement.getBooleanValue("present"));
        assertEquals(1, db.queryForObject("""
            SELECT COUNT(*) FROM tb_vision_pipeline_task p JOIN tb_vision_pipeline_state s ON s.task_id=p.task_id
            WHERE p.task_id=? AND p.last_frame_seq=1 AND p.runtime_health='HEALTHY'
              AND p.latest_asset_id=? AND s.version=1 AND s.value_json='true'
            """, Integer.class, next, replacement.getString("asset")));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event_outbox", Integer.class));
        assertEquals(1, registry.getRef(streamId));
        System.out.println("Held MPS reply: cancelled with no state or event, old PID reaped, new MPS worker succeeded");
    }

    private void verifyEvidence(JSONObject summary) throws Exception {
        var telemetry = Files.readAllLines(RUN.resolve("mps.jsonl")).stream().map(JSON::parseObject).toList();
        var assets = db.queryForList("""
            SELECT a.asset_id,a.storage_key,a.checksum,s.source_entity_id,
                round((julianday(a.expires_at)-julianday(a.ingested_at))*86400) AS ttl_seconds
            FROM tb_image_asset a
            JOIN tb_image_asset_source s ON a.asset_id=s.asset_id
            WHERE a.status='AVAILABLE' AND a.owner_id=? AND s.source_type='VISION_FRAME' AND s.source_task_id=?
              AND a.retention_policy='FRAME' AND json_extract(s.source_metadata,'$.executionId')=?
            ORDER BY a.id
            """, taskId, taskId, executionId);
        assertEquals(EXPECTED.size(), assets.size());
        assertEquals(EXPECTED.size(), telemetry.size());
        assertEquals(EXPECTED.size(), assets.stream().map(row -> row.get("source_entity_id")).distinct().count());
        assertNotEquals(assets.get(0).get("checksum"), assets.get(2).get("checksum"));
        assertEquals(summary.getString("frameId"), assets.get(4).get("source_entity_id"));
        assertEquals(summary.getJSONObject("output").getString("imageAssetRef"), assets.get(4).get("asset_id"));
        for (int i = 0; i < EXPECTED.size(); i++) {
            var frame = telemetry.get(i);
            var asset = assets.get(i);
            assertNotNull(asset.get("ttl_seconds"));
            assertEquals(TTL_SECONDS, ((Number) asset.get("ttl_seconds")).doubleValue(), 2.0);
            Path image = RUN.resolve("images").resolve((String) asset.get("storage_key"));
            assertEquals(asset.get("checksum"), sha256(image));
            verifyPicture(image, EXPECTED.get(i));
            assertEquals(asset.get("asset_id"), frame.getString("asset"));
            assertEquals(EXPECTED.get(i), frame.getBoolean("present"));
            assertTrue(EXPECTED.get(i) ? frame.getDoubleValue("confidence") >= 0.65 : frame.getDoubleValue("confidence") == 0);
            assertEquals("0", frame.getString("fallback"));
            assertEquals("mps", frame.getString("weights"));
            assertEquals("mps", frame.getString("predictor"));
            assertTrue(frame.getLongValue("mpsBytes") > 0);
            assertEquals("mps", frame.getJSONObject("runtime").getString("accelerator"));
            assertEquals("yolo26n-pose.pt", frame.getJSONObject("runtime").getString("model"));
            assertEquals("py311-mps-yolo-pose", frame.getJSONObject("runtime").getString("profile"));
            assertEquals(telemetry.get(0).getLong("pid"), frame.getLong("pid"));
            assertEquals(telemetry.get(0).getLong("modelId"), frame.getLong("modelId"));
        }
        var events = db.queryForList("""
            SELECT e.canonical_payload,r.asset_id FROM tb_vision_plugin_event e
            JOIN tb_vision_plugin_event_outbox o ON e.event_cursor=o.event_cursor
            JOIN tb_vision_pipeline_outbox_delivery d ON e.event_cursor=d.event_cursor
            JOIN tb_vision_asset_retention_request r ON e.event_id=r.event_id AND e.task_id=r.task_id
            WHERE e.task_id=? AND e.execution_id=? AND d.status='PENDING' AND d.attempt_count=0
              AND r.requested_policy='EVENT_EVIDENCE' ORDER BY e.event_cursor
            """, taskId, executionId);
        assertEquals(2, events.size());
        for (int i = 0; i < events.size(); i++) {
            var payload = JSON.parseObject((String) events.get(i).get("canonical_payload"));
            assertEquals("voglander.person.presence.changed.v1", payload.getString("eventType"));
            assertEquals(i == 0, payload.getJSONObject("transition").getBoolean("from"));
            assertEquals(i == 1, payload.getJSONObject("transition").getBoolean("to"));
            assertEquals(assets.get(2 + 2 * i).get("asset_id"), events.get(i).get("asset_id"));
            assertEquals(events.get(i).get("asset_id"), payload.getJSONObject("evidence").getString("imageAssetRef"));
        }
    }

    // Compare decoded content, since H.264 transcoding changes the JPEG bytes.
    // In particular a damaged keyframe must never count as an absent person.
    private void verifyPicture(Path image, boolean present) throws IOException {
        var actual = ImageIO.read(image.toFile());
        var expected = ImageIO.read(RUN.resolve(present ? "device/present.jpg" : "device/absent.jpg").toFile());
        assertEquals(expected.getWidth(), actual.getWidth());
        assertEquals(expected.getHeight(), actual.getHeight());
        long error = 0;
        int samples = 0;
        for (int y = 0; y < actual.getHeight(); y += 5) {
            for (int x = 0; x < actual.getWidth(); x += 5) {
                int a = actual.getRGB(x, y);
                int b = expected.getRGB(x, y);
                for (int shift = 0; shift <= 16; shift += 8) {
                    error += Math.abs(((a >> shift) & 255) - ((b >> shift) & 255));
                    samples++;
                }
            }
        }
        assertTrue((double) error / samples < 15, "capture does not match the confirmed device picture");
    }
}
