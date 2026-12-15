package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.net.URI;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.repository.runtime.RuntimeSettingsStore;
import io.github.lunasaw.voglander.web.api.business.runtime.RuntimeSettingsController;
import io.github.lunasaw.voglander.web.config.ProtocolLabRuntimeSettings;
import io.github.lunasaw.voglander.repository.config.SqliteVisionPluginSchemaMigrator;
import org.junit.jupiter.api.Test;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.sqlite.SQLiteDataSource;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletRegistrationBean;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import io.github.lunasaw.voglander.manager.manager.VisionPluginVersionManager;
import io.github.lunasaw.voglander.repository.vision.VisionPluginVersionStore;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.pubcheck.HealthCheckController;
import org.springframework.aop.support.AopUtils;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VisionPluginRegistryHttpTest {
    private static final String REGISTER = "{\"uploadRef\":\"qa-upload\",\"zipSha256\":\"" + "a".repeat(64) + "\"}";
    @TempDir Path directory;

    // Registered explicitly below. ApplicationWeb's broad scan must not install this
    // isolated Tomcat factory or its duplicate DispatcherServlet in application tests.
    @EnableWebMvc
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import({HealthCheckController.class, ControllerExceptionLogAspect.class, VisionPluginRegistryController.class,
        VisionPluginRegistry.class, VisionPluginStore.class,
        VisionPluginVersionManager.class, VisionPluginVersionStore.class, PythonPluginManagementSettings.class,
        RuntimeSettingsStore.class, RuntimeSettingsManager.class, RuntimeSettingsController.class, ProtocolLabRuntimeSettings.class,
        VisionPluginManagementCapabilityController.class, SqliteVisionPluginSchemaMigrator.class})
    static class Server {
        @Bean TomcatServletWebServerFactory factory() throws Exception {
            var factory = new TomcatServletWebServerFactory(0);
            factory.setAddress(java.net.InetAddress.getByName("127.0.0.1"));
            return factory;
        }
        @Bean DispatcherServletRegistrationBean dispatcher(org.springframework.web.context.WebApplicationContext context) {
            return new DispatcherServletRegistrationBean(new DispatcherServlet(context), "/");
        }
        @Bean AuthService auth() {
            var auth = mock(AuthService.class);
            for (long id : new long[]{1, 2}) {
                var user = new UserDTO();
                user.setId(id);
                user.setStatus(1);
                when(auth.getUserByToken("qa-" + id)).thenReturn(user);
            }
            return auth;
        }
    }

    static Stream<Arguments> errors() {
        return Stream.of(
            Arguments.of(400, 1, "", REGISTER, false),
            Arguments.of(403, 2, "", REGISTER, true),
            Arguments.of(503, 1, "", REGISTER, true),
            Arguments.of(409, 1, "/com.example.qa/1.0.0/publish", "{\"expectedRevision\":0}", false));
    }

    @ParameterizedTest
    @MethodSource("errors")
    void preservesHttpContractAndRegistry(int expected, int actor, String suffix, String body, boolean key) throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("registry.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.25-vision-plugin-registry.sql")).execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO tb_vision_plugin_version VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            "single-site","com.example.qa","1.0.0","a".repeat(64),"b".repeat(64),"cpu","seed","seed",
            "UPLOADED",0,1,null,null);
        String snapshot = "SELECT * FROM tb_vision_plugin_version ORDER BY site_key,plugin_id,plugin_version";
        var before = jdbc.queryForList(snapshot);
        try (var context = new AnnotationConfigServletWebServerApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("qa",
                java.util.Map.of("voglander.vision-plugins.enabled", "true")));
            context.getBeanFactory().registerSingleton("dataSource", source);
            context.getBeanFactory().registerSingleton("jdbcTemplate", jdbc);
            context.register(Server.class);
            context.refresh();
            assertTrue(AopUtils.isAopProxy(context.getBean(HealthCheckController.class)));
            var health = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/v1/check");
            var client = HttpClient.newHttpClient();
            assertEquals(200, client.send(HttpRequest.newBuilder(health).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            var uri = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/api/v1/vision/plugin-versions" + suffix);
            var request = HttpRequest.newBuilder(uri).header("Authorization","Bearer qa-" + actor)
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            if (key) request.header("Idempotency-Key","qa-request");
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(before, jdbc.queryForList(snapshot));
            assertEquals(expected, response.statusCode());
            assertEquals(expected, new ObjectMapper().readTree(response.body()).required("code").asInt());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        }
    }
    @Test
    void runtimePreferencePersistsAndGatesOnlyRegistryOnBothAliases() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("switch.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.21-business-runtime-settings.sql")).execute(source);
        try (var context = start(source, false)) {
            var jdbc=context.getBean(JdbcTemplate.class);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_version",Integer.class));
            var listed=request(context,"GET","/business-settings/runtime",1,null,200);
            assertEquals("pythonPluginManagementEnabled",listed.at("/data/items/1/key").asText());
            assertEquals("BOOLEAN",listed.at("/data/items/1/type").asText());
            assertEquals("DEFAULT",listed.at("/data/items/1/source").asText());
            assertFalse(listed.at("/data/items/1/value").asBoolean());
            assertEquals(0,listed.at("/data/items/1/version").asInt());
            request(context,"GET","/business-settings/runtime",2,null,403);
            request(context,"PUT",SETTING,2,"{\"value\":true,\"expectedVersion\":0}",403);
            verifyRegistryOff(context);
            verifyCapability(context,false);
            var enabled=request(context,"PUT",SETTING,1,"{\"value\":true,\"expectedVersion\":0}",200);
            assertTrue(enabled.at("/data/value").asBoolean());
            assertEquals("DATABASE",enabled.at("/data/source").asText());
            assertEquals(1,enabled.at("/data/version").asInt());
            request(context,"PUT",SETTING,1,"{\"value\":false,\"expectedVersion\":0}",409);
            request(context,"GET","/api/v1/vision/plugin-versions",1,null,200);
            request(context,"GET","/v1/vision/plugin-versions",1,null,200);
            request(context,"GET","/api/v1/vision/plugin-versions",2,null,403);
            verifyCapability(context,true);
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_version",Integer.class));
        }
        try (var context = start(source, false)) {
            assertTrue(request(context,"GET","/business-settings/runtime",1,null,200).at("/data/items/1/value").asBoolean());
            var disabled=request(context,"PUT",SETTING,1,"{\"value\":false,\"expectedVersion\":1}",200);
            assertEquals(2,disabled.at("/data/version").asInt());
            verifyRegistryOff(context);
        }
        try (var context = start(source, true)) {
            verifyRegistryOff(context);
            verifyCapability(context,false);
        }
    }

    @Test
    void unreadableRegistrySwitchReturnsUnavailableInsteadOfReportingDisabled() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("unavailable.db"));
        new ResourceDatabasePopulator(new ClassPathResource(
            "db/migration/sqlite/1.0.21-business-runtime-settings.sql")).execute(source);
        try (var context = start(source, true)) {
            verifyCapability(context, true);
            context.getBean(JdbcTemplate.class).execute("DROP TABLE tb_business_setting_kv");
            for (String base : new String[]{"/api/v1/vision", "/v1/vision"}) {
                String path = base + "/plugin-management/capabilities";
                request(context, "GET", path, 2, null, 403);
                var failure = request(context, "GET", path, 1, null, 503);
                assertEquals(503, failure.required("code").asInt());
                assertFalse(failure.has("enabled"));
                assertFalse(failure.toString().contains("tb_business_setting_kv"));
                request(context, "GET", base + "/plugin-versions", 1, null, 503);
            }
        }
    }

    private static final String SETTING="/business-settings/runtime/pythonPluginManagementEnabled";

    private AnnotationConfigServletWebServerApplicationContext start(SQLiteDataSource source, boolean defaultOn) {
        var context=new AnnotationConfigServletWebServerApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("qa",
            java.util.Map.of("voglander.vision-plugins.enabled", Boolean.toString(defaultOn),
                "user.home",directory.toString())));
        context.getBeanFactory().registerSingleton("dataSource",source);
        context.getBeanFactory().registerSingleton("jdbcTemplate",new JdbcTemplate(source));
        context.register(Server.class);
        context.refresh();
        return context;
    }

    private static void verifyRegistryOff(AnnotationConfigServletWebServerApplicationContext context) throws Exception {
        for (String prefix : new String[]{"/api/v1/vision/plugin-versions","/v1/vision/plugin-versions"}) {
            request(context,"GET",prefix,1,null,403);
            request(context,"GET",prefix+"/com.example.qa/1.0.0",1,null,403);
            request(context,"POST",prefix,1,REGISTER,403);
            for (String action : new String[]{"approve","publish","revoke"}) {
                request(context,"POST",prefix+"/com.example.qa/1.0.0/"+action,1,"{\"expectedRevision\":0}",403);
            }
        }
    }

    private static void verifyCapability(AnnotationConfigServletWebServerApplicationContext context, boolean enabled) throws Exception {
        var capability=request(context,"GET","/api/v1/vision/plugin-management/capabilities",1,null,200);
        assertEquals(enabled,capability.required("enabled").asBoolean());
        assertFalse(capability.required("runtimeAvailable").asBoolean());
        assertFalse(capability.required("syntheticVisionEnabled").asBoolean());
        request(context,"GET","/api/v1/vision/plugin-management/capabilities",2,null,403);
    }

    private static com.fasterxml.jackson.databind.JsonNode request(AnnotationConfigServletWebServerApplicationContext context,
        String method,String path,int actor,String body,int status) throws Exception {
        var uri=URI.create("http://127.0.0.1:"+context.getWebServer().getPort()+path);
        var builder=HttpRequest.newBuilder(uri).header("Authorization","Bearer qa-"+actor);
        if (body!=null) builder.header("Content-Type","application/json");
        var req=builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build();
        var response=HttpClient.newHttpClient().send(req,HttpResponse.BodyHandlers.ofString());
        assertEquals(status,response.statusCode(),response.body());
        if (path.endsWith("/plugin-management/capabilities")) {
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        }
        return new ObjectMapper().readTree(response.body());
    }

}
