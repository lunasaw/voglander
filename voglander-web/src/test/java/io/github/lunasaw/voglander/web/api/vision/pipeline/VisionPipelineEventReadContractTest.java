package io.github.lunasaw.voglander.web.api.vision.pipeline;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.client.domain.image.ImageContent;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.mapper.ImageAssetMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineEventReadMapper;
import io.github.lunasaw.voglander.service.vision.python.VisionImageAssetReadClient;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineEventReadService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineReviewAccess;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

class VisionPipelineEventReadContractTest {
    private static final String EVENTS = "/api/v1/vision/pipeline-tasks/{taskId}/events";
    private static final String ORIGINAL = EVENTS + "/{eventId}/original";
    private static final String TASK = "btask_vp_02020202020242028202020202020202";
    private static final String FIRST = "ve_03030303-0303-3303-8303-030303030301";
    private static final String LAST = "ve_03030303-0303-3303-8303-030303030304";
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final AtomicBoolean granted = new AtomicBoolean(true);
    private MockMvc mvc;
    private byte[] jpeg;
    private String checksum;

    @BeforeEach
    void prepare() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.27-vision-plugin-events.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql")).execute(source);
        var config = new MybatisConfiguration();
        config.setDatabaseId("sqlite");
        config.addMapper(VisionPipelineEventReadMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        factory.setMapperLocations(new ClassPathResource("mapper/ImageAssetMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        var assets = new ImageAssetManager();
        setField(assets, "assetMapper", session.getMapper(ImageAssetMapper.class));
        var events = new VisionPipelineEventReadManager(session.getMapper(VisionPipelineEventReadMapper.class));
        var service = new VisionPipelineEventReadService(events,
            (actor, task) -> TASK.equals(task) && (actor == 1 || (actor == 32 && granted.get())), new VisionImageAssetReadClient(assets, storage));
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("review")).thenReturn(user(32));
        when(auth.getUserByToken("operate")).thenReturn(user(31));
        when(auth.getUserByToken("admin")).thenReturn(user(1));
        var controller = new VisionPipelineEventReadController(new AuthenticatedUserResolver(auth), service);
        mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new RepeatableFilter())
            .addInterceptors(new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

        var path = Path.of("scripts/backend-regression/runner/kits/business/vgl-synthetic.jpg");
        jpeg = Files.readAllBytes(Files.exists(path) ? path : Path.of("..").resolve(path));
        checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jpeg));
        when(storage.open("frames/2")).thenAnswer(invocation -> image());
        db.update("""
            INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,owner_type,
                owner_id,subject_type,subject_id) VALUES (?,'VISION_PIPELINE','presence','ONCE','CANCELLED',?,1,
                'USER','31','CAMERA','channel')
            """, TASK, JSON.toJSONString(new JSONObject()));
        db.update("""
            INSERT INTO tb_biz_task_execution(execution_id, task_id, planned_at, state)
            VALUES ('run',?,CURRENT_TIMESTAMP,'CANCELLED')
            """, TASK);
        db.update("""
            INSERT INTO tb_vision_pipeline_task(task_id,orchestration_id,release_id,release_sha256,plan_sha256,
                device_id,channel_id,source_mode,create_time,update_time)
            VALUES (?,'graph','version',?,?,'camera','channel','DEVICE_CHANNEL',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """, TASK, "a".repeat(64), "b".repeat(64));
    }

    @AfterEach
    void close() {
        source.destroy();
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Routes {}

    @Test
    void registersReviewBeansAndRoutesOnlyWhenRuntimeIsEnabled() {
        var runner = new WebApplicationContextRunner()
            .withUserConfiguration(Routes.class, VisionPipelineEventReadController.class,
                VisionPipelineEventReadService.class, VisionPipelineEventReadManager.class)
            .withBean(AuthenticatedUserResolver.class, () -> new AuthenticatedUserResolver(mock(AuthService.class)))
            .withBean(VisionPipelineReviewAccess.class, () -> (actor, task) -> false)
            .withBean(AssetReadClient.class, () -> mock(AssetReadClient.class))
            .withBean(VisionPipelineEventReadMapper.class, () -> mock(VisionPipelineEventReadMapper.class));
        for (String mode : List.of("absent", "false", "true")) {
            var configured = mode.equals("absent") ? runner
                : runner.withPropertyValues("voglander.vision-runtime.enabled=" + mode);
            configured.run(context -> {
                assertNull(context.getStartupFailure());
                boolean enabled = mode.equals("true");
                assertEquals(enabled, !context.getBeansOfType(VisionPipelineEventReadManager.class).isEmpty());
                assertEquals(enabled, !context.getBeansOfType(VisionPipelineEventReadService.class).isEmpty());
                var routes = context.getBean(RequestMappingHandlerMapping.class).getHandlerMethods().keySet().stream()
                    .flatMap(mapping -> mapping.getPatternValues().stream()).sorted().toList();
                assertEquals(enabled ? List.of(EVENTS, ORIGINAL) : List.of(), routes, mode);
            });
        }
    }

    @Test
    void onlyCommittedChangesArePagedByObservationThenId() throws Exception {
        expect("eventsEmpty", review(EVENTS, TASK));
        changes();
        expect("events", review(EVENTS, TASK));
        var page = page(2, 1);
        assertEquals(2, page.getIntValue("total"));
        assertEquals(FIRST, page.getJSONArray("items").getJSONObject(0).getString("eventId"));
        assertTrue(page(3, 1).getJSONArray("items").isEmpty());
        change(3, "ve_zz", 1798610420000L, true);
        assertEquals("ve_zz", page(1, 1).getJSONArray("items").getJSONObject(0).getString("eventId"));
        db.update("UPDATE tb_vision_plugin_event SET site_key='foreign' WHERE event_id='ve_zz'");
        expect("events", review(EVENTS, TASK));
        verifyNoInteractions(storage);
    }

    @Test
    void rejectsInvalidWindowsAndHidesPersistenceFailures() throws Exception {
        for (String value : List.of("0", "-1", "101", "bad", "2147483648")) {
            expect("events400", review(EVENTS, TASK).param("pageSize", value));
        }
        expect("events400", review(EVENTS, TASK).param("pageNum", "0"));
        expect("eventsEmpty", review(EVENTS, TASK).param("pageSize", "100"));
        db.execute("DROP TABLE tb_vision_pipeline_transition");
        expect("events503", review(EVENTS, TASK));
        verifyNoInteractions(storage);
    }

    @Test
    void requiresCurrentTaskReviewEvenWithKnownIdentifiers() throws Exception {
        changes();
        expect("events401", get(EVENTS, TASK));
        expect("original401", get(ORIGINAL, TASK, LAST).param("token", "review"));
        expect("events403", get(EVENTS, TASK).header("Authorization", "Bearer operate"));
        expect("original403", get(ORIGINAL, TASK, LAST).header("Authorization", "Bearer operate"));
        expect("events403", review(EVENTS, "plan"));
        expect("original403", review(ORIGINAL, "other", LAST));
        expect("original404", review(ORIGINAL, TASK, "img_2"));
        expect("events", review(EVENTS, TASK));
        granted.set(false);
        expect("events403", review(EVENTS, TASK));
        expect("original403", original());
        expect("events", get(EVENTS, TASK).header("Authorization", "Bearer admin"));
        verifyNoInteractions(storage);
        var admin = mvc.perform(get(ORIGINAL, TASK, LAST).header("Authorization", "Bearer admin"))
            .andReturn().getResponse();
        assertEquals(200, admin.getStatus());
        assertArrayEquals(jpeg, admin.getContentAsByteArray());
    }

    @Test
    void returnsOnlyAuthorizedOriginalAndRechecksDuringRead() throws Exception {
        changes();
        var response = mvc.perform(original().contentType("application/json")).andReturn().getResponse();
        var expected = sample("original");
        assertEquals(expected.status(), response.getStatus());
        assertEquals("image/jpeg", response.getContentType());
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertNull(response.getHeader("Location"));
        assertNull(response.getHeader("ETag"));
        assertArrayEquals(Base64.getDecoder().decode(expected.body()), response.getContentAsByteArray());
        when(storage.open("frames/2")).thenAnswer(invocation -> {
            granted.set(false);
            return image();
        });
        expect("original403", original());
        expect("original403", original());
        verify(storage, times(2)).open("frames/2");
    }

    @Test
    void retainsHistoryWithoutServingPendingExpiredOrFailedEvidence() throws Exception {
        changes();
        db.update("UPDATE tb_vision_asset_retention_request SET status='PROCESSING' WHERE asset_id='img_2'");
        expect("eventsPending", review(EVENTS, TASK));
        expect("original409", original());
        db.update("UPDATE tb_vision_asset_retention_request SET status='MANUAL' WHERE asset_id='img_2'");
        expect("eventsUnavailable", review(EVENTS, TASK));
        expect("original503", original());
        db.update("UPDATE tb_vision_asset_retention_request SET status='SUCCEEDED' WHERE asset_id='img_2'");
        db.update("UPDATE tb_image_asset SET expires_at=? WHERE asset_id='img_2'", LocalDateTime.now().minusDays(1));
        expect("eventsExpired", review(EVENTS, TASK));
        expect("original410", original());
        db.update("UPDATE tb_image_asset SET expires_at=NULL,status='DELETED' WHERE asset_id='img_2'");
        expect("original410", original());
        db.update("DELETE FROM tb_image_asset WHERE asset_id='img_2'");
        expect("eventsUnavailable", review(EVENTS, TASK));
        expect("original404", original());
        verifyNoInteractions(storage);
    }

    @Test
    void rejectsCrossTaskBindingsAndSubstitutedReferences() throws Exception {
        changes();
        db.update("UPDATE tb_image_asset_source SET source_task_id='other' WHERE asset_id='img_2'");
        expect("original404", original());
        db.update("UPDATE tb_image_asset_source SET source_task_id=? WHERE asset_id='img_2'", TASK);
        db.update("UPDATE tb_image_asset SET owner_id='other' WHERE asset_id='img_2'");
        expect("original404", original());
        db.update("UPDATE tb_image_asset SET owner_id=? WHERE asset_id='img_2'", TASK);
        db.update("UPDATE tb_vision_asset_retention_request SET asset_id='img_1' WHERE event_id=?", LAST);
        expect("original404", original());
        db.update("UPDATE tb_vision_plugin_event SET task_id='other' WHERE event_id=?", LAST);
        expect("original404", original());
        verifyNoInteractions(storage);
    }

    @Test
    void neverReturnsStorageErrorsOrCorruptBytes() throws Exception {
        changes();
        when(storage.open("frames/2")).thenThrow(new IOException("private storage failure"))
            .thenReturn(new ImageContent(new ByteArrayInputStream(new byte[] {0}), 1));
        expect("original503", original());
        expect("original503", original());
        db.update("UPDATE tb_vision_plugin_event SET payload_sha256='corrupt' WHERE event_id=?", LAST);
        expect("events503", review(EVENTS, TASK));
        expect("original503", original());
        verify(storage, times(2)).open("frames/2");
    }

    private JSONObject page(int pageNum, int size) throws Exception {
        var response = mvc.perform(review(EVENTS, TASK).param("pageNum", String.valueOf(pageNum))
            .param("pageSize", String.valueOf(size))).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return json(response).getJSONObject("data");
    }

    private MockHttpServletRequestBuilder original() {
        return review(ORIGINAL, TASK, LAST).header("If-None-Match", "*");
    }

    private MockHttpServletRequestBuilder review(String path, Object... args) {
        return get(path, args).header("Authorization", "Bearer review");
    }

    private SharedApifox.Response sample(String name) {
        return SharedApifox.response("page:VisionPipeline:" + name, "GET", name.startsWith("events") ? EVENTS : ORIGINAL);
    }

    private void expect(String name, MockHttpServletRequestBuilder request) throws Exception {
        var expected = sample(name);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(expected.status(), response.getStatus(), name);
        assertTrue(response.getContentType().startsWith("application/json"), name);
        assertEquals(JSON.parseObject(expected.body()), json(response), name);
        if (expected.status() != 401) assertEquals("no-store", response.getHeader("Cache-Control"), name);
    }

    private static JSONObject json(MockHttpServletResponse response) throws Exception {
        return JSON.parseObject(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private UserDTO user(long actor) {
        var user = new UserDTO();
        user.setId(actor);
        user.setStatus(1);
        user.setPermissions(List.of());
        return user;
    }

    private ImageContent image() {
        return new ImageContent(new ByteArrayInputStream(jpeg), jpeg.length);
    }

    private void changes() {
        // Latest observation is committed first. Neither the cursor nor the commit time defines UI order.
        change(2, LAST, 1798610420000L, false);
        change(1, FIRST, 1798610405000L, true);
    }

    private void change(int number, String event, long millis, boolean hasPerson) {
        String key = TASK + ":report:" + number;
        String asset = "img_" + number;
        var observed = Instant.ofEpochMilli(millis);
        var payload = JSONObject.of("eventType", "voglander.person.presence.changed.v1", "taskId", TASK,
            "transitionKey", key, "imageAssetRef", asset, "observedAt", observed.toString(),
            "transition", JSONObject.of("from", !hasPerson, "to", hasPerson),
            "evidence", JSONObject.of("imageAssetRef", asset)).toJSONString();
        db.update("""
            INSERT INTO tb_vision_pipeline_transition(transition_key,transition_digest,event_id,task_id,fencing_token,created_at)
            VALUES (?,?,?,?,1,?)
            """, key, "digest", event, TASK, LocalDateTime.ofInstant(observed, ZoneOffset.UTC));
        db.update("""
            INSERT INTO tb_vision_plugin_event(event_cursor,site_key,execution_id,task_id,detector,event_id,
                accepted_attempt,accepted_at_ms,payload_sha256,canonical_payload) VALUES (?,'default','run',?,'report',?,1,?,?,?)
            """, 10 - number, TASK, event, 50 - number, VisionPipelineState.sha256(payload), payload);
        db.update("""
            INSERT INTO tb_vision_asset_retention_request(request_id,asset_id,event_id,task_id,requested_policy,
                grace_until,status,fencing_token,update_time) VALUES (?,?,?,?,'EVENT_EVIDENCE',CURRENT_TIMESTAMP,
                'SUCCEEDED',1,CURRENT_TIMESTAMP)
            """, "vr_" + event, asset, event, TASK);
        db.update("""
            INSERT INTO tb_image_asset(asset_id,asset_name,storage_provider,storage_key,content_type,image_format,
                file_size,width,height,checksum,captured_at,ingested_at,owner_type,owner_id,retention_policy)
            VALUES (?,?,'LOCAL',?,'image/jpeg','JPEG',?,96,64,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,
                'VISION_PIPELINE',?,'EVENT_EVIDENCE')
            """, asset, asset, "frames/" + number, jpeg.length, checksum, TASK);
        db.update("""
            INSERT INTO tb_image_asset_source(asset_id,source_type,source_system,source_entity_type,source_entity_id,source_task_id)
            VALUES (?,'VISION_FRAME','VOGLANDER_VISION_RUNTIME','VISION_FRAME',?,?)
            """, asset, "frame_" + number, TASK);
    }
}
