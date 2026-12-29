package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.sqlite.SQLiteDataSource;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.intergration.wrapper.image.storage.LocalImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.zlm.ZlmMediaSnapshotAdapter;
import io.github.lunasaw.voglander.manager.assembler.MediaSessionAssembler;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;
import io.github.lunasaw.voglander.manager.service.impl.DeviceChannelServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.ImageAssetServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.ImageAssetSourceServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.MediaSessionServiceImpl;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.repository.mapper.DeviceChannelMapper;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetMapper;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetSourceMapper;
import io.github.lunasaw.voglander.repository.mapper.MediaSessionMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineStateMapper;
import io.github.lunasaw.voglander.repository.vision.runtime.JdbcVisionPipelineStatePort;
import io.github.lunasaw.voglander.service.image.CaptureStreamLeaseService;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.RedisLiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.impl.MediaPlayServiceImpl;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.service.vision.python.ConfiguredTrustedPythonPluginCatalog;
import io.github.lunasaw.voglander.service.vision.python.LocalPythonRuntimeSupervisor;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog;
import io.github.lunasaw.voglander.service.vision.python.UdsPythonWorkerTransport;
import io.github.lunasaw.voglander.service.vision.python.VisionImageAssetReadClient;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPersonNodeExecutor;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPluginExecutor;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonRuntimeProperties;
import io.github.lunasaw.voglander.service.vision.runtime.VisionFrameLoop;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineFrameRuntime;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskHandler;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionEventReporterNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionImageAssetStoreNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionZlmSnapshotNodeExecutor;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.config.ZlmProperties;
import io.github.lunasaw.zlm.node.impl.DefaultNodeSupplier;
import io.github.lunasaw.zlm.node.service.impl.NodeServiceImpl;

/** Opt-in hardware test. Run via scripts/vision-mps-chain/run.py, outside the default Surefire patterns. */
class VisionMpsChainIT {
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
    private static final String TASK = "mps_pipeline";
    private static final String EXECUTION = "mps_execution";
    private final Path run = Path.of(System.getenv("CHAIN_DIR"));
    private final RedisLiveStreamRegistry registry = new RedisLiveStreamRegistry();
    private JdbcTemplate db;
    private SqlSessionTemplate sql;
    private String streamId;

    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions { }

    @Test
    void continuousPresenceOnMps() throws Exception {
        var device = JSON.parseObject(Files.readString(run.resolve("device/ready.json")));
        assertEquals("127.0.0.1", device.getString("host"));
        String deviceId = device.getString("deviceId");
        String channelId = device.getString("channelId");
        streamId = "gb_live_" + deviceId + "_" + channelId;
        var properties = workerProperties();
        var connection = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHAIN_REDIS_PORT")));
        connection.afterPropertiesSet();
        try (var beans = new AnnotationConfigApplicationContext();
             var worker = new LocalPythonRuntimeSupervisor(properties)) {
            configureDatabase(beans, properties);
            var leases = registerStream(device, new StringRedisTemplate(connection));
            var assets = beans.getBean(ImageAssetManager.class);
            var images = new ImageProperties();
            var storage = new LocalImageStorageService(run.resolve("images"), images.getStorage().getWorkerNode());
            var transport = new UdsPythonWorkerTransport(new VisionImageAssetReadClient(assets, storage),
                Path.of(properties.getSocket()), properties.getMaxImageBytes());
            var catalog = beans.getBeanProvider(TrustedPythonPluginCatalog.class);
            var python = new VisionPythonPluginExecutor(transport, worker, catalog, properties);
            var runtime = new VisionPipelineFrameRuntime(List.of(
                new VisionZlmSnapshotNodeExecutor(leases, snapshotAdapter(device), images),
                new VisionImageAssetStoreNodeExecutor(storage, assets, new ImageValidationService(), images),
                new VisionPythonPersonNodeExecutor(python, catalog, properties), new VisionEventReporterNodeExecutor()));
            var state = beans.getBean(VisionPipelineStateManager.class);
            var handler = new VisionPipelineTaskHandler(new VisionFrameLoop(runtime), Optional.empty(), Optional.of(state));
            var plan = new OrchestrationCompiler().compile(GRAPH);
            var payload = JSONObject.of("payloadVersion", 1, "runtimeMode", "CONTINUOUS", "planJson", GRAPH,
                "orchestration", JSONObject.of("releaseId", "mps_release", "graphSha256", plan.graphSha256(),
                    "planSha256", plan.planSha256()),
                "source", JSONObject.of("deviceId", deviceId, "channelId", channelId, "sourceMode", "DEVICE_CHANNEL"),
                "sampling", JSONObject.of("intervalSeconds", 5, "frameTtlSeconds", 900, "maxFrames", EXPECTED.size()));
            handler.validate(new TaskCreateContext("USER", "local", null, null, null), payload);
            var summary = handler.execute(claim(payload), payload).resultSummary();
            assertEquals("COMPLETED", summary.getString("status"), summary::toString);
            assertEquals("HEALTHY", summary.getString("health"));
            assertEquals(EXPECTED.size(), summary.getIntValue("frames"));
            assertTrue(summary.getJSONObject("output").getBooleanValue("hasPerson"));
            verifyEvidence(summary);
        } finally {
            connection.destroy();
        }
    }

    private VisionPythonRuntimeProperties workerProperties() throws Exception {
        var config = new VisionPythonRuntimeProperties();
        config.setEnabled(true);
        config.setProfile("py311-mps-yolo-pose");
        config.setAccelerator("mps");
        config.setSocket(run.resolve("worker.sock").toString());
        config.setPythonExecutable(run.resolve("venv/bin/python").toString());
        config.setWorkerScript(System.getenv("CHAIN_WORKER"));
        config.setModelPath(System.getenv("CHAIN_MODEL"));
        config.setJobTimeout(Duration.ofSeconds(50));
        config.setBundleSha256(sha256(Path.of(config.getWorkerScript())));
        config.setModelAssetSha256(sha256(Path.of(config.getModelPath())));
        var manifest = run.resolve("plugin.json");
        Files.writeString(manifest, JSONObject.of("id", config.getPluginId(), "version", config.getPluginVersion(),
            "profile", config.getProfile(), "bundleSha256", config.getBundleSha256(),
            "modelAssetSha256", config.getModelAssetSha256()).toJSONString());
        config.setManifestSha256(sha256(manifest));
        return config;
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private void configureDatabase(AnnotationConfigApplicationContext beans, VisionPythonRuntimeProperties config)
        throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + Files.createFile(run.resolve("chain.db")));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.27-vision-plugin-events.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.62-vision-outbox-delivery.sql")).execute(source);
        db = new JdbcTemplate(source);
        var mybatis = new MybatisConfiguration();
        mybatis.setDatabaseId("sqlite");
        mybatis.addMapper(DeviceChannelMapper.class);
        mybatis.addMapper(MediaSessionMapper.class);
        mybatis.addMapper(VisionPipelineStateMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(mybatis);
        factory.setDataSource(source);
        factory.setMapperLocations(new ClassPathResource("mapper/ImageAssetMapper.xml"),
            new ClassPathResource("mapper/ImageAssetSourceMapper.xml"),
            new ClassPathResource("mapper/BizTaskExecutionMapper.xml"));
        sql = new SqlSessionTemplate(factory.getObject());
        beans.getEnvironment().getPropertySources().addFirst(new MapPropertySource("runtime",
            Map.of("voglander.vision-runtime.enabled", "true", "voglander.vision-runtime.python.enabled", "true")));
        var registry = beans.getBeanFactory();
        registry.registerSingleton("jdbc", db);
        registry.registerSingleton("transactionManager", new DataSourceTransactionManager(source));
        registry.registerSingleton("imageMapper", sql.getMapper(ImageAssetMapper.class));
        registry.registerSingleton("sourceMapper", sql.getMapper(ImageAssetSourceMapper.class));
        registry.registerSingleton("stateMapper", sql.getMapper(VisionPipelineStateMapper.class));
        registry.registerSingleton("python", config);
        beans.register(Transactions.class, ImageAssetManager.class, ImageAssetServiceImpl.class,
            ImageAssetSourceServiceImpl.class, ConfiguredTrustedPythonPluginCatalog.class,
            JdbcVisionPipelineStatePort.class, VisionPipelineStateManager.class);
        beans.refresh();
    }

    // The device process owns the active stream. Register its real RTSP address for
    // MediaPlayServiceImpl's reuse path, without starting the application's SIP stack.
    private CaptureStreamLeaseService registerStream(JSONObject device, StringRedisTemplate redis) {
        db.update("INSERT INTO tb_device_channel (device_id, channel_id, status) VALUES (?,?,1)",
            device.getString("deviceId"), device.getString("channelId"));
        var channelService = new DeviceChannelServiceImpl();
        setField(channelService, "baseMapper", sql.getMapper(DeviceChannelMapper.class));
        var channels = new DeviceChannelManager();
        setField(channels, "deviceChannelService", channelService);
        var sessionService = new MediaSessionServiceImpl();
        setField(sessionService, "baseMapper", sql.getMapper(MediaSessionMapper.class));
        var sessions = new MediaSessionManager();
        setField(sessions, "mediaSessionService", sessionService);
        setField(sessions, "mediaSessionAssembler", new MediaSessionAssembler());
        var cache = new RedisCache();
        cache.redisTemplate = redis;
        var locks = new RedisLockUtil();
        setField(locks, "redisCache", cache);
        setField(registry, "stringRedisTemplate", redis);
        var info = new LiveSessionInfo();
        info.setStatus(MediaSessionConstant.Status.ACTIVE);
        info.setSessionType(MediaSessionConstant.Type.PLAY);
        info.setNodeServerId("chain");
        assertTrue(device.getString("streamUrl").startsWith("rtsp://127.0.0.1:"));
        info.setPlayUrlsJson(JSONObject.of("rtsp", device.getString("streamUrl")).toJSONString());
        registry.putSession(streamId, info);
        assertEquals(1, registry.incRef(streamId));
        var media = new MediaPlayServiceImpl();
        setField(media, "deviceChannelManager", channels);
        setField(media, "mediaSessionManager", sessions);
        setField(media, "liveStreamRegistry", registry);
        setField(media, "stringRedisTemplate", redis);
        setField(media, "redisLockUtil", locks);
        return new CaptureStreamLeaseService(media, registry);
    }

    private ZlmMediaSnapshotAdapter snapshotAdapter(JSONObject device) throws IOException {
        var node = new ZlmNode();
        node.setEnabled(true);
        node.setServerId("chain");
        assertEquals("http://127.0.0.1:" + device.getIntValue("httpPort"), device.getString("apiUrl"));
        node.setHost(device.getString("apiUrl"));
        node.setSecret(Files.readString(Path.of(device.getString("secretFile"))).strip());
        var zlm = new ZlmProperties();
        zlm.setNodes(List.of(node));
        zlm.afterPropertiesSet();
        var nodes = new NodeServiceImpl();
        setField(nodes, "nodeSupplier", new DefaultNodeSupplier(zlm));
        return new ZlmMediaSnapshotAdapter(nodes);
    }

    private ClaimedTaskContext claim(JSONObject payload) {
        var source = payload.getJSONObject("source");
        var plan = payload.getJSONObject("orchestration");
        db.update("""
            INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,owner_type,owner_id)
            VALUES (?,'VISION_PIPELINE','MPS','ONCE','RUNNING',?,1,'USER','local')
            """, TASK, payload.toJSONString());
        db.update("""
            INSERT INTO tb_biz_task_execution(task_id,execution_id,state,planned_at)
            VALUES (?,?,'PENDING',CURRENT_TIMESTAMP)
            """, TASK, EXECUTION);
        db.update("""
            INSERT INTO tb_vision_pipeline_task(task_id,orchestration_id,release_id,release_sha256,plan_sha256,
                device_id,channel_id,source_mode,fencing_token,create_time,update_time)
            VALUES (?,'presence',?,?,?,?,?,'DEVICE_CHANNEL',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """, TASK, plan.getString("releaseId"), plan.getString("graphSha256"), plan.getString("planSha256"),
            source.getString("deviceId"), source.getString("channelId"));
        var executions = sql.getMapper(BizTaskExecutionMapper.class);
        String token = UUID.randomUUID().toString();
        var now = LocalDateTime.now();
        assertEquals(1, executions.claim(EXECUTION, 0, token, "local", now, now.plusMinutes(2)));
        return new ClaimedTaskContext(TASK, EXECUTION, token, 1, 0, 0, 0, Clock.systemDefaultZone(), progress -> {
            assertEquals(1, executions.updateProgress(EXECUTION, token, progress.getCurrent(), progress.getTotal(),
                progress.getMessage(), progress.getRevision(), progress.getReportedAt()));
            afterFrame(progress.getCurrent().intValue());
        }, () -> executions.heartbeat(EXECUTION, token, LocalDateTime.now(), LocalDateTime.now().plusMinutes(2)) == 1,
            () -> !"RUNNING".equals(db.queryForObject("SELECT state FROM tb_biz_task WHERE task_id=?", String.class, TASK)));
    }

    private void afterFrame(int n) {
        assertEquals(1, registry.getRef(streamId), "capture reference leaked");
        var rows = db.queryForList("SELECT value_json,version FROM tb_vision_pipeline_state WHERE task_id=?", TASK);
        int count = db.queryForObject("SELECT count(*) FROM tb_vision_plugin_event_outbox", Integer.class);
        System.out.printf("frame=%d state=%s outbox=%d%n", n, rows, count);
        assertEquals(1, rows.size(), "missing committed presence for frame " + n);
        assertEquals(EXPECTED.get(n - 1).toString(), rows.get(0).get("value_json"));
        assertEquals(1 + (n - 1) / 2, ((Number) rows.get(0).get("version")).intValue());
        assertEquals((n - 1) / 2, count);
        if (n == 2 || n == 4) {
            try {
                var process = new ProcessBuilder(System.getenv("CHAIN_DEVICE"), "switch", run.resolve("device").toString(),
                    n == 2 ? "absent" : "present").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(run.resolve("switch.log").toFile())).start();
                if (!process.waitFor(35, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    fail("device switch timed out");
                }
                assertEquals(0, process.exitValue(), "device switch failed");
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
    }

    private void verifyEvidence(JSONObject summary) throws Exception {
        var telemetry = Files.readAllLines(run.resolve("mps.jsonl")).stream().map(JSON::parseObject).toList();
        var assets = db.queryForList("""
            SELECT a.asset_id,a.storage_key,a.checksum,s.source_entity_id FROM tb_image_asset a
            JOIN tb_image_asset_source s ON a.asset_id=s.asset_id
            WHERE a.status='AVAILABLE' AND a.owner_id=? AND s.source_type='VISION_FRAME' AND s.source_task_id=?
            ORDER BY a.id
            """, TASK, TASK);
        assertEquals(EXPECTED.size(), assets.size());
        assertEquals(EXPECTED.size(), telemetry.size());
        assertEquals(EXPECTED.size(), assets.stream().map(row -> row.get("source_entity_id")).distinct().count());
        assertNotEquals(assets.get(0).get("checksum"), assets.get(2).get("checksum"));
        assertEquals(summary.getString("frameId"), assets.get(4).get("source_entity_id"));
        assertEquals(summary.getJSONObject("output").getString("imageAssetRef"), assets.get(4).get("asset_id"));
        for (int i = 0; i < EXPECTED.size(); i++) {
            var frame = telemetry.get(i);
            var asset = assets.get(i);
            assertEquals(asset.get("checksum"), sha256(run.resolve("images").resolve((String) asset.get("storage_key"))));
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
            """, TASK, EXECUTION);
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
}
