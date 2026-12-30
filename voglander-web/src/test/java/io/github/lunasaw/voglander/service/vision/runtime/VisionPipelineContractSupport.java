package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineRuntimeContext;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationCommand;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.config.CacheTestConfig;
import io.github.lunasaw.voglander.config.TestRedisConfig;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.service.image.CaptureStreamLeaseService;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.web.ApplicationWeb;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;

@SpringBootTest(classes = ApplicationWeb.class, properties = {
    "voglander.vision-runtime.enabled=true", "voglander.vision-runtime.python.enabled=true",
    "voglander.task.runtime-enabled=false", "sip.enable=false", "sse.type=local",
    "mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl",
    "voglander.vision-runtime.python.bundle-sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "voglander.vision-runtime.python.manifest-sha256=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "voglander.vision-runtime.python.model-asset-sha256=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
})
@ActiveProfiles("test")
@Import({CacheTestConfig.class, TestRedisConfig.class})
@Transactional
abstract class VisionPipelineContractSupport {
    static final String TEMPLATES = "/api/v1/vision/pipeline-templates";
    static final String PUBLISH = TEMPLATES + "/publish";
    static final String GRANTS = TEMPLATES + "/{releaseId}/grants";
    static final String CHANNELS = TEMPLATES + "/{releaseId}/channels";
    static final String TASKS = "/api/v1/vision/pipeline-tasks";
    static final String PREVIEW = TASKS + "/preview";
    static final String CONTROL = TASKS + "/{taskId}/control";
    private static final String PREFIX = "page:VisionPipeline:";
    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate db;
    @MockitoBean AuthService auth;
    @MockitoBean CaptureStreamLeaseService leases;
    @MockitoBean MediaSnapshotAdapter snapshots;
    @MockitoBean PythonRuntimeSupervisor supervisor;
    @MockitoBean PythonWorkerTransport worker;
    @Autowired AssetReadClient images;
    @Autowired VisionPipelineMenuAccess menu;
    @Autowired VisionPipelineReviewAccess review;
    @Autowired BizTaskExecutionMapper claims;
    @Autowired VisionPipelineExecutionManager executions;
    @Autowired VisionPipelineStateManager states;
    @Autowired BizTaskManager tasks;
    @Autowired BizTaskExecutionManager taskExecutions;
    @Autowired BusinessTaskAuthorizationService authorization;
    private MockMvc mvc;
    String releaseId;
    String taskId;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        for (long id : List.of(1L, 31L, 32L, 33L)) {
            var actor = new UserDTO();
            actor.setId(id);
            actor.setStatus(1);
            when(auth.getUserByToken("actor" + id)).thenReturn(actor);
        }
    }

    void setupAssignments() throws Exception {
        publish();
        db.update("INSERT INTO tb_role(id,role_name) VALUES (31,'pipeline-test')");
        assertEquals(3, db.update("""
            INSERT INTO tb_role_menu(role_id,menu_id) SELECT 31,min(id) FROM tb_menu
            WHERE status=1 AND permission IN ('Device:Device:Query','Device:Cmd:Live','Image:Collection:Create')
            GROUP BY permission
            """));
        for (long id : List.of(31L, 32L, 33L)) {
            db.update("INSERT INTO tb_user(id,username,password) VALUES (?,?,?)", id, "pipeline-" + id, UUID.randomUUID().toString());
            if (id != 32) db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (?,31)", id);
        }
        var channel = expected("channels", "GET", CHANNELS).getJSONArray("data").getJSONObject(0);
        db.update("""
            INSERT INTO tb_device(device_id,name,status,ip,port,server_ip)
            VALUES (?,?,1,'127.0.0.1',5060,'127.0.0.1')
            """, channel.getString("deviceId"), channel.getString("deviceName"));
        db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES (?,?,1,?)",
            channel.getString("deviceId"), channel.getString("channelId"), channel.getString("channelName"));
        grant("grant");
        grant("grantReview");
    }

    String executionId() {
        return db.queryForObject("SELECT execution_id FROM tb_biz_task_execution WHERE task_id=?", String.class, taskId);
    }

    Claim claim() {
        var execution = executionId();
        var now = LocalDateTime.now();
        assertEquals(1, claims.claim(execution, 0, "worker", "worker1", now, now.plusMinutes(2)));
        var claim = new Claim(taskId, execution, 1, 1, "worker");
        executions.start(claim);
        return claim;
    }

    VisionStateMutationResult apply(Claim claim, String frame, boolean present, long version) {
        db.update("""
            INSERT INTO tb_image_asset(asset_id,asset_name,storage_provider,storage_key,content_type,image_format,file_size,
                width,height,checksum,captured_at,ingested_at,owner_type,owner_id,retention_policy)
            VALUES(?,?,'LOCAL',?,'image/jpeg','JPEG',100,10,10,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'VISION_PIPELINE',?,'FRAME')
            """, "asset_" + frame, frame, frame, "d".repeat(64), taskId);
        db.update("""
            INSERT INTO tb_image_asset_source(asset_id,source_type,source_system,source_entity_type,source_entity_id,source_task_id)
            VALUES(?,'VISION_FRAME','VOGLANDER_VISION_RUNTIME','VISION_FRAME',?,?)
            """, "asset_" + frame, frame, taskId);
        long last = expected("tasks", "GET", TASKS).getJSONObject("data").getJSONArray("items")
            .getJSONObject(0).getLongValue("lastAnalysisTime");
        var command = VisionStateMutationCommand.person(taskId, "publishEvent", frame, present, version,
            claim.attempt(), "asset_" + frame, Instant.ofEpochMilli(last - (version == 0 ? 5000 : 0)));
        return states.apply(command, new VisionPipelineRuntimeContext("default", claim.executionId(),
            claim.attempt(), frame, claim.token(), claim.scheduleVersion(), Instant.now()));
    }

    String state() {
        return db.queryForObject("SELECT state FROM tb_biz_task WHERE task_id=?", String.class, taskId);
    }

    void control(String action, long actor, String sample) throws Exception {
        expect(write(CONTROL, JSONObject.of("action", action), taskId), actor, sample, "POST", CONTROL);
    }

    void start() throws Exception {
        var reply = exchange(write(TASKS, source("one")), 31, 200);
        taskId = reply.getJSONObject("data").getString("taskId");
        assertTrue(taskId.matches("btask_vp_[a-f0-9]{32}"));
        assertEquals(expected("start", "POST", TASKS), reply);
    }

    JSONObject source(String key) {
        var input = fixture("grant", "POST", GRANTS);
        input.keySet().retainAll(List.of("deviceId", "channelId"));
        input.put("releaseId", releaseId);
        if (key != null) input.put("idempotencyKey", key);
        return input;
    }

    void grant(String key) throws Exception {
        expect(write(GRANTS, fixture(key, "POST", GRANTS), releaseId), 1, key, "POST", GRANTS);
    }

    MockHttpServletRequestBuilder write(String path, JSONObject data, String... args) {
        return post(path, (Object[]) args).contentType(MediaType.APPLICATION_JSON).content(JSON.toJSONBytes(data));
    }

    void publish() throws Exception {
        var reply = exchange(post(PUBLISH), 1, 200);
        releaseId = reply.getJSONObject("data").getString("releaseId");
        assertTrue(releaseId.matches("vrel_[a-f0-9]{32}"));
        assertEquals(expected("publishAdmin", "POST", PUBLISH), reply);
    }

    JSONObject expect(MockHttpServletRequestBuilder request, long actor, String key, String method, String path)
        throws Exception {
        var sample = SharedApifox.response(PREFIX + key, method, path);
        var actual = exchange(request, actor, sample.status());
        assertEquals(expected(key, method, path), actual, key);
        return actual;
    }

    JSONObject expected(String key, String method, String path) {
        String raw = SharedApifox.response(PREFIX + key, method, path).body();
        if (releaseId != null) raw = raw.replace(fixture("publishAdmin", "POST", PUBLISH).getString("releaseId"), releaseId);
        if (taskId != null) raw = raw.replace(fixture("start", "POST", TASKS).getString("taskId"), taskId);
        return JSON.parseObject(raw);
    }

    JSONObject fixture(String key, String method, String path) {
        return JSON.parseObject(SharedApifox.response(PREFIX + key, method, path).body()).getJSONObject("data");
    }

    JSONObject exchange(MockHttpServletRequestBuilder request, long actor, int status) throws Exception {
        if (actor > 0) request.header("Authorization", "Bearer actor" + actor);
        var result = mvc.perform(request).andReturn();
        var response = result.getResponse();
        if (response.getStatus() != status && result.getResolvedException() != null) {
            throw result.getResolvedException();
        }
        assertEquals(status, response.getStatus());
        if (status != 401) assertEquals("no-store", response.getHeader("Cache-Control"));
        return JSON.parseObject(response.getContentAsString(StandardCharsets.UTF_8));
    }
}
