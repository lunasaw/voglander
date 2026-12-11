package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;

import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.sqlite.SQLiteDataSource;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginRuntimeTask;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import static org.junit.jupiter.api.Assertions.*;

final class VisionPluginEventReadHttpTest {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final String A = "/api/v1/vision/plugins/tasks/task-A/events";
    private static final String B = "/api/v1/vision/plugins/tasks/task-B/events";

    @Test void realHttpReconnectAndTaskSiteScope() throws Exception {
        var dir = Files.createTempDirectory("plugin-events-http-");
        var source = database(dir);
        var core = new VisionPluginEventCore(source, Clock.systemUTC());
        var a = bind(core, "site-A", "task-A", "execution-A");
        var b = bind(core, "site-A", "task-B", "execution-B");
        var c = bind(core, "site-B", "task-A", "execution-C");
        long first = append(core, a, "first");
        append(core, b, "hidden-task");
        append(core, c, "hidden-site");
        long next = append(core, a, "second");
        try (var web = new Server(dir, source, true, true)) {
            assertEquals(401, get(web, A + "/stream", null, null).statusCode());
            assertEquals(403, get(web, B + "/stream", "synthetic-test", null).statusCode());
            assertEquals(401, get(web, A + "/stream", "wrong-token", null).statusCode());
            assertEquals(400, get(web, A + "/stream", "synthetic-test", "9223372036854775808").statusCode());
            assertEquals(400, get(web, A + "/stream?limit=101", "synthetic-test", null).statusCode());

            var stream = HTTP.send(request(web, A + "/stream", "synthetic-test", null), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, stream.statusCode());
            assertTrue(stream.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
            assertEquals("no-store", stream.headers().firstValue("Cache-Control").orElseThrow());
            try (var body = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                assertEquals("retry: 2000", body.readLine());
                assertEquals("", body.readLine());
                assertEquals("id: " + first, body.readLine());
                assertEquals("event: vision-detected", body.readLine());
                var line = body.readLine();
                assertTrue(line.startsWith("data: ") && line.contains("\"eventId\":\"first\""), line);
                assertFalse(line.contains("private-result") || line.contains("evidence"));
                assertEquals("", body.readLine());
            } // Client closes the response, then reconnects with the last complete event.
            web.mayRead.set(false);
            assertEquals(403, get(web, A + "/stream", "synthetic-test", Long.toString(first)).statusCode());
            web.mayRead.set(true);
            append(core, b, "hidden-other");
            long later = append(core, a, "later");
            var replay = get(web, A + "/stream", "synthetic-test", Long.toString(first));
            assertEquals(200, replay.statusCode());
            assertEquals(java.util.List.of("id: " + next, "id: " + later),
                replay.body().lines().filter(line -> line.startsWith("id: ")).toList());
            assertFalse(replay.body().contains("hidden") || replay.body().contains("private-result"));
            var page = get(web, A + "?after=" + first + "&limit=1", "synthetic-test", null);
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("\"eventId\":\"second\"") && !page.body().contains("\"eventId\":\"later\""));
            assertTrue(page.body().contains("\"hasMore\":true"));
            assertFalse(get(web, A + "/stream", "synthetic-test", Long.toString(later)).body().contains("\nid:"));
            assertEquals(405, HTTP.send(HttpRequest.newBuilder(web.uri.resolve(A)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer synthetic-test").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test void disabledAndUnavailableAuthorityFailClosed() throws Exception {
        var dir = Files.createTempDirectory("plugin-events-disabled-");
        var source = database(dir);
        try (var web = new Server(dir, source, false, true)) {
            assertEquals(404, get(web, A + "/stream", "synthetic-test", null).statusCode());
        }
        try (var web = new Server(dir, source, true, false)) {
            assertEquals(403, get(web, A + "/stream", "synthetic-test", null).statusCode());
            assertEquals(403, get(web, A, "synthetic-test", null).statusCode());
        }
    }

    @Test void realNativeOwnerAndPermissionRevocationOnReconnect() throws Exception {
        var dir = Files.createTempDirectory("plugin-native-permission-");
        var source = database(dir);
        var clock = Clock.systemDefaultZone();
        try (var conn = source.getConnection(); var st = conn.createStatement()) {
            for (String file : new String[]{"voglander-sqlite.sql","migration/sqlite/1.0.9-durable-business-task-engine.sql",
                "migration/sqlite/1.0.31-vision-plugin-native-task.sql"})
                ScriptUtils.executeSqlScript(conn, new FileSystemResource(Path.of("../sql",file)));
            st.execute("""
                INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,owner_type,
                owner_id,organization_id) VALUES ('task-A','VISION_PLUGIN','synthetic','ONCE','RUNNING','{}',1,'USER','100','site-A')
                """);
            try (var p = conn.prepareStatement("""
                INSERT INTO tb_biz_task_execution(execution_id,task_id,planned_at,state,attempt_count,max_attempts,claim_token,lease_until)
                VALUES ('execution-A','task-A',?,'RUNNING',1,2,'trusted-local-test-claim',?)
                """)) {
                p.setObject(1,java.time.LocalDateTime.now(clock));
                p.setObject(2,java.time.LocalDateTime.now(clock).plusMinutes(2));
                p.executeUpdate();
            }
        }
        var runtime = new VisionPluginRuntimeTask(source,clock,"site-A",(site,plugin,version,profile,detector) ->
            Optional.of(new VisionPluginRuntimeTask.PublishedProfile(plugin,version,"a".repeat(64),profile,detector,"CPU")));
        runtime.bind(100,"task-A","safe.fixture","1.0.0","cpu","person");
        String value = """
            {"specversion":"1.0","type":"voglander.vision.detected.v1","source":"urn:voglander:execution:execution-A",
            "id":"native-first","time":"2026-11-01T00:00:00Z","data":{"detectionType":"person","confidence":1}}
            """;
        var receipt = runtime.append(new VisionPluginRuntimeTask.Claim("task-A","execution-A",1,"trusted-local-test-claim"),
            value.getBytes(StandardCharsets.UTF_8));
        try (var web = new Server(dir,source,true,false,true)) {
            var visible = get(web,A+"/stream","synthetic-test",null);
            assertEquals(200,visible.statusCode());
            assertTrue(visible.body().contains("native-first"));
            var cursor = Long.toString(receipt.cursor());
            web.user.setPermissions(java.util.List.of());
            assertEquals(403,get(web,A+"/stream","synthetic-test",cursor).statusCode());
            web.user.setPermissions(java.util.List.of(TaskConstant.PERMISSION_QUERY));
            web.user.setStatus(0);
            assertEquals(403,get(web,A+"/stream","synthetic-test",cursor).statusCode());
            web.user.setStatus(1);
            try (var conn = source.getConnection(); var st = conn.createStatement()) {
                st.execute("UPDATE tb_biz_task SET owner_id='200' WHERE task_id='task-A'");
            }
            assertEquals(403,get(web,A+"/stream","synthetic-test",cursor).statusCode());
            web.user.setId(200L);
            assertEquals(403,get(web,A+"/stream","synthetic-test",cursor).statusCode());
        }
    }

    private static SQLiteDataSource database(Path dir) throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + dir.resolve("archive.db"));
        try (var c = source.getConnection(); var st = c.createStatement()) {
            for (var sql : Files.readString(Path.of("../sql/migration/sqlite/1.0.27-vision-plugin-events.sql")).split(";"))
                if (!sql.isBlank()) st.execute(sql);
        }
        return source;
    }

    private static VisionPluginEventCore.Binding bind(VisionPluginEventCore core, String site, String task, String exec) throws Exception {
        var b = new VisionPluginEventCore.Binding(site, task, exec, "person", 1);
        core.open(b, System.currentTimeMillis() + 120_000);
        return b;
    }

    private static long append(VisionPluginEventCore core, VisionPluginEventCore.Binding b, String id) throws Exception {
        String value = """
            {"specversion":"1.0","type":"voglander.vision.detected.v1","time":"2026-11-01T00:00:00Z",
            "source":"urn:voglander:execution:%s","id":"%s","data":{"detectionType":"person","confidence":0.85,"result":{"extra":"private-result"}}}
            """.formatted(b.execution(), id);
        return core.append(b, value.getBytes(StandardCharsets.UTF_8)).cursor();
    }

    private static HttpRequest request(Server web, String path, String bearer, String last) {
        var request = HttpRequest.newBuilder(web.uri.resolve(path)).timeout(Duration.ofSeconds(5));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        if (last != null) request.header("Last-Event-ID", last);
        return request.build();
    }

    private static HttpResponse<String> get(Server web, String path, String bearer, String last) throws Exception {
        return HTTP.send(request(web, path, bearer, last), HttpResponse.BodyHandlers.ofString());
    }

    @Configuration @EnableWebMvc
    static class Mvc {}

    private static final class Server implements AutoCloseable {
        private final Tomcat tomcat = new Tomcat();
        private final AnnotationConfigWebApplicationContext spring = new AnnotationConfigWebApplicationContext();
        private final URI uri;
        private final UserDTO user = new UserDTO();
        private final AtomicBoolean mayRead = new AtomicBoolean(true);
        Server(Path base, DataSource source, boolean enabled, boolean hasAuthorizer) throws Exception {
            this(base,source,enabled,hasAuthorizer,false);
        }
        Server(Path base, DataSource source, boolean enabled, boolean hasAuthorizer, boolean nativeAuthority) throws Exception {
            spring.register(Mvc.class, VisionPluginEventReadController.class);
            if (nativeAuthority) spring.register(NativeVisionPluginTaskReadAccess.class);
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",java.util.Map.of(
                "voglander.vision.plugins.event-read-enabled", Boolean.toString(enabled),
                "voglander.vision.plugins.native-runtime-binding-enabled", Boolean.toString(nativeAuthority),
                "voglander.vision-plugins.site-key", "site-A")));
            spring.addBeanFactoryPostProcessor(factory -> {
                factory.registerSingleton("dataSource", source);
                user.setId(100L);
                user.setStatus(1);
                user.setPermissions(java.util.List.of(TaskConstant.PERMISSION_QUERY));
                var auth = (AuthService) Proxy.newProxyInstance(AuthService.class.getClassLoader(), new Class<?>[]{AuthService.class},
                    (proxy, method, args) -> method.getName().equals("getUserByToken") && "synthetic-test".equals(args[0]) ? user : null);
                factory.registerSingleton("auth", new AuthenticatedUserResolver(auth));
                if (hasAuthorizer) factory.registerSingleton("taskAccess", (VisionPluginTaskEventAccess) (actor, task) ->
                    mayRead.get() && actor.getId().equals(100L) && task.equals("task-A")
                        ? Optional.of(new VisionPluginTaskEventAccess.AuthorizedTask("site-A", task)) : Optional.empty());
            });
            tomcat.setBaseDir(Files.createTempDirectory(base,"tomcat-").toString());
            tomcat.setPort(0);
            tomcat.getConnector().setProperty("address", "127.0.0.1");
            var context = tomcat.addContext("", base.toString());
            var wrapper = Tomcat.addServlet(context, "mvc", new DispatcherServlet(spring));
            wrapper.setLoadOnStartup(1);
            context.addServletMappingDecoded("/", "mvc");
            tomcat.start();
            uri = URI.create("http://127.0.0.1:" + tomcat.getConnector().getLocalPort());
        }
        @Override public void close() throws Exception {
            try { tomcat.stop(); } finally { tomcat.destroy(); if (spring.isActive()) spring.close(); }
        }
    }
}
