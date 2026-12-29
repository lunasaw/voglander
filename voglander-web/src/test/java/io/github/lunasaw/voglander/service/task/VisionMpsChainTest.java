package io.github.lunasaw.voglander.service.task;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.config.TaskManagementConfigUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.RedisLiveStreamRegistry;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionReleaseService;
import io.github.lunasaw.voglander.web.ApplicationWeb;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.config.ZlmProperties;
import io.github.lunasaw.zlm.node.NodeSupplier;
import io.github.lunasaw.zlm.node.impl.DefaultNodeSupplier;

/** Opt-in hardware test. The runner supplies private SQLite, Redis, ZLM and worker paths. */
@EnabledIfEnvironmentVariable(named = "VOG_TEST_MPS_CHAIN", matches = "true")
@SpringBootTest(classes = {ApplicationWeb.class, VisionMpsChainTest.Config.class})
@ActiveProfiles("test")
@DirtiesContext
@TestPropertySource(properties = {
    "voglander.task.enabled=true", "voglander.task.runtime-enabled=true",
    "voglander.vision-runtime.enabled=true", "voglander.vision-runtime.python.enabled=true",
    "voglander.vision-runtime.python.profile=py311-mps-yolo-pose", "voglander.vision-runtime.python.accelerator=mps",
    "voglander.vision-runtime.python.socket=${CHAIN_DIR}/worker.sock",
    "voglander.vision-runtime.python.python-executable=${CHAIN_DIR}/venv/bin/python",
    "voglander.vision-runtime.python.worker-script=${CHAIN_WORKER}",
    "voglander.vision-runtime.python.manifest-path=${CHAIN_DIR}/plugin.json",
    "voglander.vision-runtime.python.model-path=${CHAIN_MODEL}", "voglander.vision-runtime.python.job-timeout=50s",
    "voglander.image.storage.local-root=${CHAIN_DIR}/images",
    "spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:${CHAIN_DIR}/chain.db?busy_timeout=10000",
    "spring.cache.type=redis", "voglander.test.mock-redis=false",
    "spring.data.redis.url=redis://127.0.0.1:${CHAIN_REDIS_PORT}/0",
    "spring.data.redis.host=127.0.0.1", "spring.data.redis.port=${CHAIN_REDIS_PORT}", "spring.data.redis.database=0",
    "sse.type=local", "gateway.gb28181.store.type=memory", "zlm.enable=true",
    "sip.enable=false", "local.sip.enable=false", "sip.server.enabled=false", "local.sip.server.enabled=false",
    "sip.client.enabled=false", "local.sip.client.enabled=false", "sip.server.listen-ip=127.0.0.1",
    "sip.server.port=${CHAIN_SIP_PORT}", "local.sip.server.port=${CHAIN_SIP_PORT}",
    "sip.client.port=${CHAIN_CLIENT_PORT}", "local.sip.client.port=${CHAIN_CLIENT_PORT}",
    "mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl"
})
class VisionMpsChainTest {
    private static final Path RUN = Path.of(System.getenv("CHAIN_DIR"));
    private static final long ACTOR = 70823;
    // The simulator verifies switches via its own getSnap loop (16s plus the last snapshot).
    // Leave time between production captures for a confirmed change even under CPU contention.
    private static final int INTERVAL_SECONDS = 25;
    private static final int TTL_SECONDS = 777; // Deliberately different from the runtime default of 900.
    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"presence","revision":1,
         "displayName":"Presence","entryNode":"snap","exitNodes":["report"],
         "nodes":[{"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"},
                  {"id":"person","kind":"yolo.person","plugin":{"id":"lunasaw.yolo-person",
                   "version":"1.0.0","profile":"py311-mps-yolo-pose"},"config":{"confidenceMin":0.65}},
                  {"id":"report","kind":"event.reporter"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
                  {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
                  {"from":"person","to":"report","fromPort":"result","toPort":"result"}]}
        """;
    private static final List<Boolean> EXPECTED = List.of(true, true, false, false, true);

    @Autowired private JdbcTemplate db;
    @Autowired private RedisLiveStreamRegistry registry;
    @Autowired private LettuceConnectionFactory redis;
    @Autowired private VisionReleaseService releases;
    @Autowired private VisionPipelineTaskService pipelines;
    @Autowired private BusinessTaskRuntime runtime;
    @Autowired private BizTaskManager tasks;
    private String taskId;
    private String executionId;
    private String streamId;

    @DynamicPropertySource
    static void pins(DynamicPropertyRegistry properties) throws Exception {
        var bundle = sha256(Path.of(System.getenv("CHAIN_WORKER")));
        var model = sha256(Path.of(System.getenv("CHAIN_MODEL")));
        var manifest = RUN.resolve("plugin.json");
        Files.writeString(manifest, JSONObject.of("id", "lunasaw.yolo-person", "version", "1.0.0",
            "profile", "py311-mps-yolo-pose", "bundleSha256", bundle, "modelAssetSha256", model).toJSONString());
        var digest = sha256(manifest);
        properties.add("voglander.vision-runtime.python.bundle-sha256", () -> bundle);
        properties.add("voglander.vision-runtime.python.model-asset-sha256", () -> model);
        properties.add("voglander.vision-runtime.python.manifest-sha256", () -> digest);
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private static JSONObject device() throws IOException {
        var device = JSON.parseObject(Files.readString(RUN.resolve("device/ready.json")));
        assertEquals("127.0.0.1", device.getString("host"));
        assertEquals("http://127.0.0.1:" + device.getIntValue("httpPort"), device.getString("apiUrl"));
        assertTrue(device.getString("streamUrl").startsWith("rtsp://127.0.0.1:"));
        return device;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        // Keep periodic retention, delivery and other scheduled jobs away from the committed observations.
        @Bean
        static BeanDefinitionRegistryPostProcessor isolateRuntime() {
            return registry -> {
                registry.removeBeanDefinition(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME);
                // ApplicationWeb also scans the unrelated SIP test adapter from the test classpath.
                if (registry.containsBeanDefinition("mockDeviceAdapter")) registry.removeBeanDefinition("mockDeviceAdapter");
            };
        }

        @Bean
        @Primary
        NodeSupplier localNodes() throws IOException {
            var device = device();
            var node = new ZlmNode();
            node.setEnabled(true);
            node.setServerId(device.getString("mediaServerId"));
            node.setHost(device.getString("apiUrl"));
            node.setSecret(Files.readString(Path.of(device.getString("secretFile"))).strip());
            var zlm = new ZlmProperties();
            zlm.setNodes(List.of(node));
            zlm.afterPropertiesSet();
            return new DefaultNodeSupplier(zlm);
        }

    }

    @Test
    void continuousPresenceOnMps() throws Exception {
        assertEquals(RUN.resolve("chain.db").toRealPath(),
            Path.of(db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class)).toRealPath());
        assertEquals("127.0.0.1", redis.getHostName());
        assertEquals(0, redis.getDatabase());
        assertEquals(Integer.parseInt(System.getenv("CHAIN_REDIS_PORT")), redis.getPort());
        try (var connection = redis.getConnection()) {
            assertEquals(System.getenv("CHAIN_REDIS_PID"), connection.serverCommands().info("server").getProperty("process_id"));
        }
        var device = device();
        verifyMaterial(device, true);
        registerSource(device);
        var release = releases.publish(ACTOR, 0, GRAPH);
        var request = new VisionPipelineTaskService.Request(release.releaseId(), device.getString("deviceId"),
            device.getString("channelId"), INTERVAL_SECONDS, TTL_SECONDS, EXPECTED.size());
        taskId = pipelines.create(ACTOR, "mps-presence", request);
        assertEquals(taskId, pipelines.create(ACTOR, "mps-presence", request));
        executionId = db.queryForObject("""
            SELECT execution_id FROM tb_biz_task_execution WHERE task_id=? AND state='PENDING' AND attempt_count=0
            """, String.class, taskId);
        executeAndObserve();
        verifyResult(release.releaseId(), release.planSha256());
        verifyUnboundedControls(release.releaseId(), device);
        verifyCancellationDuringReply(release.releaseId(), device);
    }

    private void registerSource(JSONObject device) {
        db.update("INSERT INTO tb_user(id,username,password) VALUES (?,'mps-observer',?)", ACTOR, UUID.randomUUID().toString());
        db.update("INSERT INTO tb_role(id,role_name) VALUES (?,'mps-capture')", ACTOR);
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (?,?)", ACTOR, ACTOR);
        assertEquals(3, db.update("""
            INSERT INTO tb_role_menu(role_id,menu_id)
            SELECT ?,min(id) FROM tb_menu WHERE status=1 AND permission IN
                ('Device:Device:Query','Device:Cmd:Live','Image:Collection:Create') GROUP BY permission
            """, ACTOR));
        String deviceId = device.getString("deviceId");
        String channelId = device.getString("channelId");
        db.update("""
            INSERT INTO tb_device(device_id,name,status,ip,port,server_ip)
            VALUES (?,'MPS Camera',1,'127.0.0.1',?,'127.0.0.1')
            """, deviceId, device.getIntValue("controlPort"));
        db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES (?,?,1,'MPS stream')",
            deviceId, channelId);
        // Reuse the device process's real, already-published stream and hold one independent reference.
        streamId = "gb_live_" + deviceId + "_" + channelId;
        var info = new LiveSessionInfo();
        info.setStatus(MediaSessionConstant.Status.ACTIVE);
        info.setSessionType(MediaSessionConstant.Type.PLAY);
        info.setNodeServerId(device.getString("mediaServerId"));
        info.setPlayUrlsJson(JSONObject.of("rtsp", device.getString("streamUrl")).toJSONString());
        registry.putSession(streamId, info);
        assertEquals(1, registry.incRef(streamId));
    }

    private void executeAndObserve() throws Exception {
        // Drive the same scan used in production, including the dispatcher and bounded worker pool.
        runtime.tick();
        for (int n = 1; n <= EXPECTED.size(); n++) {
            awaitFrame(taskId, n, n == 1 ? 90 : 45);
            afterFrame(n);
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> "COMPLETED".equals(tasks.getForExecution(taskId).getState()));
    }

    private void awaitFrame(String id, int expected, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (true) {
            var status = db.queryForMap("""
                SELECT p.last_frame_seq, e.state, e.failure_code FROM tb_vision_pipeline_task p
                JOIN tb_biz_task_execution e ON p.task_id=e.task_id WHERE p.task_id=?
                """, id);
            int seq = ((Number) status.get("last_frame_seq")).intValue();
            if (seq == expected) return;
            if (seq > expected || !List.of("PENDING", "RUNNING").contains(status.get("state"))
                || System.nanoTime() > deadline) {
                fail("Missing frame " + expected + ", observed " + status);
            }
            Thread.sleep(100);
        }
    }

    private BizTaskCommandDTO command(String id, String action) {
        var command = new BizTaskCommandDTO();
        command.setTaskId(id);
        command.setActorType("USER");
        command.setActorId(String.valueOf(ACTOR));
        command.setCommand(action);
        command.setExpectedVersion(tasks.getForExecution(id).getVersion());
        return command;
    }

    private void verifyUnboundedControls(String release, JSONObject device) throws Exception {
        var request = new VisionPipelineTaskService.Request(release, device.getString("deviceId"), device.getString("channelId"));
        String id = pipelines.create(ACTOR, "mps-controls", request);
        try {
            runtime.tick();
            awaitFrame(id, 1, 45);
            assertEquals("PAUSED", tasks.pause(command(id, "PAUSE")).getState());
            // More than one default slot must pass without another capture. The lease stays live.
            runtime.tick();
            await().pollInterval(Duration.ofMillis(250)).during(Duration.ofSeconds(6)).atMost(Duration.ofSeconds(10))
                .until(() -> db.queryForObject("""
                    SELECT COUNT(*) FROM tb_vision_pipeline_task p
                    JOIN tb_biz_task_execution e ON e.task_id=p.task_id
                    JOIN tb_biz_task t ON t.task_id=e.task_id
                    WHERE p.task_id=? AND p.last_frame_seq=1 AND p.interval_seconds=5
                      AND p.runtime_health='HEALTHY' AND e.state='RUNNING' AND e.attempt_count=1
                      AND e.lease_until IS NOT NULL AND t.state='PAUSED'
                    """, Integer.class, id) == 1);
            assertEquals("RUNNING", tasks.resume(command(id, "RESUME")).getState());
            awaitFrame(id, 2, 30);
            assertEquals("CANCELLING", tasks.cancel(command(id, "CANCEL")).getState());
            await().atMost(Duration.ofSeconds(20)).until(() -> "CANCELLED".equals(tasks.getForExecution(id).getState()));
            runtime.tick();
            assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM tb_vision_pipeline_task p JOIN tb_biz_task_execution e ON e.task_id=p.task_id
                JOIN tb_vision_pipeline_state s ON s.task_id=p.task_id
                WHERE p.task_id=? AND p.last_frame_seq=2 AND p.runtime_health='HEALTHY'
                  AND e.state='CANCELLED' AND e.attempt_count=1 AND e.lease_until IS NULL AND e.claim_token IS NULL
                  AND s.version=1 AND s.value_json='true'
                """, Integer.class, id));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event WHERE task_id=?", Integer.class, id));
            assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tb_image_asset WHERE owner_id=?", Integer.class, id));
            assertEquals(1, registry.getRef(streamId));
            var telemetry = Files.readAllLines(RUN.resolve("mps.jsonl")).stream().map(JSON::parseObject).toList();
            assertEquals(EXPECTED.size() + 2, telemetry.size());
            for (var frame : telemetry.subList(EXPECTED.size(), telemetry.size())) {
                assertEquals(telemetry.get(0).getLong("modelId"), frame.getLong("modelId"));
                assertEquals(telemetry.get(0).getLong("pid"), frame.getLong("pid"));
                assertEquals("mps", frame.getString("predictor"));
                assertEquals("0", frame.getString("fallback"));
                assertTrue(frame.getBooleanValue("present"));
            }
            System.out.println("Unbounded pipeline: PAUSED > 5s, resumed, CANCELLED with lease released, 2 captures and 0 events");
        } finally {
            if (List.of("PAUSED", "RUNNING").contains(tasks.getForExecution(id).getState())) {
                tasks.cancel(command(id, "CANCEL"));
            }
        }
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

    private void afterFrame(int n) throws Exception {
        var pipeline = db.queryForMap("""
            SELECT p.runtime_health,p.last_error_code,p.consecutive_invalid_frames,p.blocked_reason,p.latest_frame_at,
                p.latest_asset_id,c.image_asset_id,c.frame_id,c.checkpoint_status,c.completed_node_id
            FROM tb_vision_pipeline_task p JOIN tb_vision_pipeline_checkpoint c ON p.task_id=c.task_id
            WHERE p.task_id=? AND c.execution_id=? AND c.fencing_token=p.fencing_token AND p.fencing_token=1
              AND p.plan_sha256=c.input_sha256 AND p.last_frame_seq=?
            """, taskId, executionId, n);
        assertEquals("HEALTHY", pipeline.get("runtime_health"), pipeline::toString);
        assertNull(pipeline.get("last_error_code"));
        assertNull(pipeline.get("blocked_reason"));
        assertEquals(0, pipeline.get("consecutive_invalid_frames"));
        assertNotNull(pipeline.get("latest_frame_at"));
        assertEquals("COMPLETED", pipeline.get("checkpoint_status"));
        assertEquals("asset", pipeline.get("completed_node_id"));
        assertEquals(pipeline.get("latest_asset_id"), pipeline.get("image_asset_id"));
        var source = db.queryForMap("""
            SELECT a.asset_id,s.source_entity_id FROM tb_image_asset a
            JOIN tb_image_asset_source s ON a.asset_id=s.asset_id
            WHERE s.source_task_id=? ORDER BY a.id DESC LIMIT 1
            """, taskId);
        assertEquals(source.get("asset_id"), pipeline.get("latest_asset_id"));
        assertEquals(source.get("source_entity_id"), pipeline.get("frame_id"));
        assertEquals(1, registry.getRef(streamId), "capture reference leaked");
        var rows = db.queryForList("SELECT value_json,version FROM tb_vision_pipeline_state WHERE task_id=?", taskId);
        int count = db.queryForObject("SELECT count(*) FROM tb_vision_plugin_event_outbox", Integer.class);
        System.out.printf("frame=%d state=%s outbox=%d%n", n, rows, count);
        assertEquals(1, rows.size(), "missing committed presence for frame " + n);
        assertEquals(EXPECTED.get(n - 1).toString(), rows.get(0).get("value_json"));
        assertEquals(1 + (n - 1) / 2, ((Number) rows.get(0).get("version")).intValue());
        assertEquals((n - 1) / 2, count);
        if (n == 2 || n == 4) {
            var process = new ProcessBuilder(System.getenv("CHAIN_DEVICE"), "switch", RUN.resolve("device").toString(),
                n == 2 ? "absent" : "present").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(RUN.resolve("switch.log").toFile())).start();
            if (!process.waitFor(35, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("device switch timed out");
            }
            assertEquals(0, process.exitValue(), "device switch failed");
            verifyMaterial(device(), EXPECTED.get(n));
        }
    }

    private static void verifyMaterial(JSONObject current, boolean present) throws Exception {
        assertEquals(present ? "present" : "absent", current.getString("material"));
        String source = System.getenv(present ? "PERSON_JPEG" : "ABSENT_JPEG");
        if (source != null && !source.isBlank()) {
            assertEquals(sha256(Path.of(source)), current.getString("sourceSha256"), "unexpected simulator input");
        }
    }

    private void verifyResult(String releaseId, String planSha) throws Exception {
        var result = db.queryForMap("""
            SELECT t.state AS task_state,t.success_count,t.last_execution_id,e.state,e.execution_id,e.attempt_count,
                e.progress_current,e.failure_code,e.result_summary,e.result_ref_type,e.result_ref_id,p.last_frame_seq,
                p.latest_asset_id,p.runtime_health,p.release_id,p.plan_sha256,p.frame_ttl_seconds,p.interval_seconds,c.frame_id
            FROM tb_biz_task t JOIN tb_biz_task_execution e ON t.task_id=e.task_id
            JOIN tb_vision_pipeline_task p ON p.task_id=t.task_id
            JOIN tb_vision_pipeline_checkpoint c ON c.task_id=p.task_id
            WHERE t.task_id=? AND t.owner_type='USER' AND t.owner_id=? AND t.task_mode='ONCE' AND t.task_type='VISION_PIPELINE'
            """, taskId, String.valueOf(ACTOR));
        assertEquals("COMPLETED", result.get("task_state"));
        assertEquals("SUCCEEDED", result.get("state"));
        assertEquals(executionId, result.get("last_execution_id"));
        assertEquals(executionId, result.get("execution_id"));
        assertEquals(1, result.get("success_count"));
        assertEquals(1, result.get("attempt_count"));
        assertNull(result.get("failure_code"));
        assertEquals(EXPECTED.size(), result.get("progress_current"));
        assertEquals(EXPECTED.size(), result.get("last_frame_seq"));
        assertEquals(releaseId, result.get("release_id"));
        assertEquals(planSha, result.get("plan_sha256"));
        assertEquals(INTERVAL_SECONDS, result.get("interval_seconds"));
        assertEquals(TTL_SECONDS, result.get("frame_ttl_seconds"));
        assertEquals("HEALTHY", result.get("runtime_health"));
        assertEquals("VISION_PIPELINE_FRAME", result.get("result_ref_type"));
        assertEquals(result.get("frame_id"), result.get("result_ref_id"));
        var summary = JSON.parseObject((String) result.get("result_summary"));
        assertEquals("COMPLETED", summary.getString("status"), summary::toString);
        assertEquals("HEALTHY", summary.getString("health"));
        assertEquals(EXPECTED.size(), summary.getIntValue("frames"));
        assertTrue(summary.getJSONObject("output").getBooleanValue("hasPerson"));
        assertEquals(result.get("latest_asset_id"), summary.getJSONObject("output").getString("imageAssetRef"));
        assertEquals(result.get("frame_id"), summary.getString("frameId"));
        verifyEvidence(summary);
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
