package io.github.lunasaw.voglander.web.api.vision.plugin;

import java.net.URI;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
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

    @TestConfiguration
    @EnableWebMvc
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import({HealthCheckController.class, ControllerExceptionLogAspect.class, VisionPluginRegistryController.class,
        VisionPluginRegistry.class, VisionPluginStore.class})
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
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO tb_vision_plugin_version VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            "single-site","com.example.qa","1.0.0","a".repeat(64),"b".repeat(64),"cpu","seed","seed",
            "UPLOADED",0,1,null,null);
        String snapshot = "SELECT * FROM tb_vision_plugin_version ORDER BY site_key,plugin_id,plugin_version";
        var before = jdbc.queryForList(snapshot);
        try (var context = new AnnotationConfigServletWebServerApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("qa",
                java.util.Map.of("voglander.vision-plugins.enabled", "true")));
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
}
