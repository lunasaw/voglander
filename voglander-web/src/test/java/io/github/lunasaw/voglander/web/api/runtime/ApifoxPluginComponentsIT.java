package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.sqlite.SQLiteDataSource;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.vision.plugin.events.ApifoxPlanFixture;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionClipEvidence;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionClipEvidenceController;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginEventReadController;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginTaskEventAccess;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginTasksController;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;

/** Standalone MVC component evidence only. It cannot satisfy the separate ApplicationWeb startup requirement. */
class ApifoxPluginComponentsIT {
    private static final String PLUGIN = "pair:plugin:";
    private static final String ROOT = "/api/v1/vision/plugins/tasks";
    @TempDir Path directory;
    private final String actor = UUID.randomUUID().toString();
    private final String withoutQuery = UUID.randomUUID().toString();
    private final Tomcat tomcat = new Tomcat();
    private final AnnotationConfigWebApplicationContext mvc = new AnnotationConfigWebApplicationContext();
    private final SQLiteDataSource db = new SQLiteDataSource();
    private ContractHttp http;
    private byte[] clip;
    private VisionClipEvidence.Binding archive;

    @Configuration @EnableWebMvc static class Mvc {}

    @BeforeEach
    void startComponents() throws Exception {
        var contract = new ContractHttp(0);
        var plan = contract.expected(PLUGIN + "created");
        db.setUrl("jdbc:sqlite:" + directory.resolve("plugins.db"));
        var planner = ApifoxPlanFixture.create(db, (code, version) ->
            code.equals(plan.get("regionCode")) && version.equals(plan.get("regionVersion"))
                ? Optional.of(plan.getString("regionLabel")) : Optional.empty());
        var user = new UserDTO();
        user.setId(7L);
        user.setStatus(1);
        user.setPermissions(List.of(TaskConstant.PERMISSION_QUERY, TaskConstant.PERMISSION_CONTROL));
        var auth = mock(AuthService.class);
        when(auth.getUserByToken(actor)).thenReturn(user);
        var restricted = new UserDTO();
        restricted.setId(8L);
        restricted.setStatus(1);
        restricted.setPermissions(List.of());
        when(auth.getUserByToken(withoutQuery)).thenReturn(restricted);
        String task = contract.expected(PLUGIN + "grant").getString("taskId");
        VisionPluginTaskEventAccess access = (owner, id) -> user.getId().equals(owner.getId()) && id.equals(task)
            ? Optional.of(new VisionPluginTaskEventAccess.AuthorizedTask("local-test", task)) : Optional.empty();
        var provider = new VisionClipEvidence.ArchiveProvider() {
            @Override public Optional<VisionClipEvidence.Binding> resolve(VisionClipEvidence.Event event) {
                return Optional.ofNullable(archive);
            }

            @Override public ByteArrayInputStream open(VisionClipEvidence.Binding selected) {
                assertEquals(archive, selected);
                return new ByteArrayInputStream(clip);
            }
        };
        mvc.register(Mvc.class, VisionPluginTasksController.class, VisionPluginEventReadController.class,
            VisionClipEvidenceController.class, GlobalExceptionHandler.class);
        mvc.getEnvironment().getPropertySources().addFirst(new MapPropertySource("component-test", Map.of(
            "voglander.vision.plugins.task-planning-enabled", "true",
            "voglander.vision.plugins.event-read-enabled", "true",
            "voglander.vision.plugins.evidence-read-enabled", "true")));
        mvc.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("db", db);
            factory.registerSingleton("auth", new AuthenticatedUserResolver(auth));
            factory.registerSingleton("planner", planner);
            factory.registerSingleton("access", access);
            factory.registerSingleton("archive", provider);
        });
        tomcat.setBaseDir(directory.resolve("server").toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        var context = tomcat.addContext("", directory.toString());
        Tomcat.addServlet(context, "mvc", new DispatcherServlet(mvc)).setLoadOnStartup(1);
        context.addServletMappingDecoded("/", "mvc");
        tomcat.start();
        http = new ContractHttp(tomcat.getConnector().getLocalPort());
    }

    @AfterEach
    void stopComponents(TestInfo info) throws Exception {
        try {
            if (http != null) http.record(info.getTestMethod().orElseThrow().getName());
        } finally {
            tomcat.stop();
            tomcat.destroy();
            mvc.close();
        }
    }

    @Test
    void componentPluginQueryDenied() throws Exception {
        String binding = "page:VisionTasks:denied";
        var controller = mvc.getBean(VisionPluginTasksController.class);
        var denied = assertThrows(ResponseStatusException.class, () -> controller.list("Bearer " + withoutQuery, 50));
        http.measure("controllerStatus", denied.getStatusCode().value());
        var reply = http.send(binding, "GET", ROOT + "?limit=50", withoutQuery, null, null);
        assertAll(() -> assertEquals(reply.trace().get("expectedHttp"), denied.getStatusCode().value()),
            () -> http.matches(reply));
    }

    @Test
    void componentPlanHoldsOnVerifiedCatalog() throws Exception {
        for (var key : List.of("caps", "catalog")) {
            String binding = PLUGIN + key;
            var result = get(binding);
            assertEquals(JSON.parse(http.text(binding)), JSON.parse(result.bytes()));
            result.trace().put("check", "exact");
        }
        var empty = http.send(PLUGIN + "empty", "GET", ROOT + "?limit=50", actor, null, null);
        assertEquals(empty.trace().get("expectedHttp"), empty.status());
        assertEquals(JSON.parse(http.text(PLUGIN + "empty")), JSON.parse(empty.bytes()));
        empty.trace().put("check", "exact");
        var create = PLUGIN + "created";
        var reply = http.send(create, "POST", ROOT, actor, http.cases.body(create),
            http.cases.header(create, "Idempotency-Key"));
        assertEquals(reply.trace().get("expectedHttp"), reply.status());
        var item = reply.json();
        var id = item.getString("id");
        assertTrue(id.matches("vplan_[a-f0-9]{32}"));
        String placeholder = http.expected(create).getString("id");
        http.cases.bind(placeholder, id);
        for (var key : List.of("created", "detail", "list")) {
            var binding = PLUGIN + key;
            var result = key.equals("created") ? reply : get(binding);
            assertEquals(JSON.parse(http.text(binding).replace(placeholder, id)), JSON.parse(result.bytes()));
            result.trace().put("check", "bound-plan");
        }
    }

    @Test
    void componentLargeCursorStreamAndEvidence() throws Exception {
        var page = http.expected(PLUGIN + "events");
        var event = page.getJSONArray("events").getJSONObject(0);
        var grant = http.expected(PLUGIN + "grant");
        var task = grant.getString("taskId");
        String site = "local-test";
        long cursor = Long.parseLong(event.getString("cursor"));
        assertTrue(cursor > (1L << 53));
        assertEquals(event.get("cursor"), grant.get("eventCursor"));
        assertEquals(event.get("eventId"), grant.get("eventId"));
        long observedAt = grant.getLongValue("recordingStartMs") + grant.getLongValue("offsetMs");
        var jdbc = new JdbcTemplate(db);
        // Only the external event source is seeded, via the persisted event and outbox. Use the approved time.
        var payload = JSONObject.of("time", Instant.ofEpochMilli(observedAt).toString()).toJSONString();
        jdbc.update("""
            INSERT INTO tb_vision_plugin_event(event_cursor,site_key,execution_id,task_id,detector,event_id,
                accepted_attempt,accepted_at_ms,payload_sha256,canonical_payload)
                VALUES(?,?,?,?,?,?,1,?,?,?)
            """, cursor, site, event.get("executionId"), task, event.get("detectionType"), event.get("eventId"),
            event.get("acceptedAtMs"), sha(payload.getBytes(StandardCharsets.UTF_8)), payload);
        jdbc.update("INSERT INTO tb_vision_plugin_event_outbox(event_cursor,site_key) VALUES(?,?)", cursor, site);
        var observed = get(PLUGIN + "events");
        assertEquals(page, observed.json());
        observed.trace().put("check", "exact");
        var stream = get(PLUGIN + "stream");
        assertTrue(stream.type().startsWith("text/event-stream"));
        assertEquals(http.text(PLUGIN + "stream"), new String(stream.bytes(), StandardCharsets.UTF_8));
        stream.trace().put("check", "sse-exact");
        assertEquals(event.get("cursor"), http.cases.header(PLUGIN + "streamIdle", "Last-Event-ID"));
        var idle = get(PLUGIN + "streamIdle");
        assertTrue(idle.type().startsWith("text/event-stream"));
        assertEquals(http.text(PLUGIN + "streamIdle"), new String(idle.bytes(), StandardCharsets.UTF_8));
        idle.trace().put("check", "sse-idle");
        var availability = get(PLUGIN + "available");
        assertEquals(http.expected(PLUGIN + "available"), availability.json());
        availability.trace().put("check", "exact");
        clip = http.binary(PLUGIN + "clip", "video/mp4");
        long duration = grant.getLongValue("expiresAtMs") - event.getLongValue("acceptedAtMs");
        long expires = System.currentTimeMillis() + duration;
        archive = new VisionClipEvidence.Binding(site, task, event.getString("executionId"), event.getString("eventId"),
            cursor, "isolated-object", sha(clip), "video/mp4", clip.length, grant.getLongValue("recordingStartMs"),
            grant.getLongValue("offsetMs"), grant.getLongValue("durationMs"), expires);
        var grantReply = get(PLUGIN + "grant");
        var locator = grantReply.json();
        assertEquals(grant.keySet(), locator.keySet());
        for (var field : List.of("eventCursor", "eventId", "taskId", "offsetMs", "durationMs", "recordingStartMs")) {
            assertEquals(grant.get(field), locator.get(field));
        }
        assertEquals(expires, locator.getLongValue("expiresAtMs"));
        var path = locator.getString("mediaPath");
        String expected = grant.getString("mediaPath");
        assertEquals(expected.substring(0, expected.lastIndexOf('/')), path.substring(0, path.lastIndexOf('/')));
        String revision = path.substring(path.lastIndexOf('/') + 1);
        assertTrue(revision.matches("[0-9a-f]{64}"));
        http.cases.bind(expected.substring(expected.lastIndexOf('/') + 1), revision);
        grantReply.trace().put("check", "renewed-grant");
        http.checkBytes(get(PLUGIN + "clip"), "video/mp4", clip);
    }

    private ContractHttp.Reply get(String key) throws Exception {
        var reply = http.send(key, "GET", http.cases.path(key), actor, null, null);
        assertEquals(reply.trace().get("expectedHttp"), reply.status(), key);
        assertEquals(true, reply.trace().get("noStore"));
        return reply;
    }

    private static String sha(byte[] source) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
    }
}
