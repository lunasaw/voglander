package io.github.lunasaw.voglander.web.api.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import io.github.lunasaw.voglander.config.CacheTestConfig;
import io.github.lunasaw.voglander.config.TestRedisConfig;
import io.github.lunasaw.voglander.web.ApplicationWeb;
import lombok.extern.slf4j.Slf4j;

/** Each switch must boot independently with the application's controller advice in place. */
@Slf4j
class VisionPluginStartupTest {
    private static final String TASKS = "/api/v1/vision/plugins/tasks";
    private static final String EVENTS = TASKS + "/{task}/events";

    @TempDir
    static Path directory;

    @SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1", "local.sip.enable=false", "local.sip.server.enabled=false",
            "local.sip.client.enabled=false", "sip.enable=false", "sse.type=local",
            "voglander.stream-proxy.scheduled-sync.enabled=false",
            "mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl"
        })
    @ActiveProfiles("test")
    @Import({CacheTestConfig.class, TestRedisConfig.class})
    @DirtiesContext
    static class Defaults {
        @DynamicPropertySource
        static void isolate(DynamicPropertyRegistry properties) throws IOException {
            Path home = Files.createTempDirectory(directory, "application-");
            properties.add("spring.datasource.dynamic.datasource.master.url",
                () -> "jdbc:sqlite:" + home.resolve("startup.db") + "?busy_timeout=10000");
            properties.add("user.home", home::toString);
            properties.add("voglander.image.storage.local-root", () -> home.resolve("images").toString());
        }
    }

    @TestPropertySource(properties = "voglander.vision.plugins.task-planning-enabled=true")
    static class Planning extends Defaults {}

    @TestPropertySource(properties = "voglander.vision.plugins.event-read-enabled=true")
    static class Events extends Defaults {}

    @TestPropertySource(properties = "voglander.vision.plugins.evidence-read-enabled=true")
    static class Evidence extends Defaults {}

    @Test
    void disabledByDefault() throws Exception {
        assertMappings(Defaults.class);
    }

    @Test
    void taskPlanning() throws Exception {
        assertMappings(Planning.class,
            "GET " + TASKS + "/capabilities", "GET " + TASKS + "/catalog",
            "GET " + TASKS, "GET " + TASKS + "/{task}", "POST " + TASKS);
    }

    @Test
    void eventRead() throws Exception {
        assertMappings(Events.class, "GET " + EVENTS, "GET " + EVENTS + "/stream");
    }

    @Test
    void evidenceRead() throws Exception {
        assertMappings(Evidence.class,
            "GET " + EVENTS + "/evidence-capability", "GET " + EVENTS + "/{cursor}/evidence",
            "GET " + EVENTS + "/{cursor}/evidence/clip/{version}");
    }

    private void assertMappings(Class<? extends Defaults> candidate, String... expected) throws Exception {
        var manager = new TestContextManager(candidate);
        ConfigurableApplicationContext context;
        try {
            manager.beforeTestClass();
            context = (ConfigurableApplicationContext) manager.getTestContext().getApplicationContext();
            assertThat(context.getEnvironment().getProperty("local.server.port", Integer.class)).isPositive();
            Path home = Path.of(context.getEnvironment().getRequiredProperty("user.home"));
            assertThat(home.resolve("startup.db")).startsWith(directory).isRegularFile();
            var mappings = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
            var actual = new ArrayList<String>();
            mappings.getHandlerMethods().forEach((mapping, handler) -> {
                for (String path : mapping.getPatternValues()) {
                    if (path.equals(TASKS) || path.startsWith(TASKS + "/")) {
                        assertThat(AopUtils.isAopProxy(handler.createWithResolvedBean().getBean())).as(path).isTrue();
                        var methods = mapping.getMethodsCondition().getMethods();
                        assertThat(methods).as(path).isNotEmpty();
                        methods.forEach(method -> actual.add(method + " " + path));
                    }
                }
            });
            log.info("Plugin mappings for {} = {}", candidate.getSimpleName(), actual);
            assertThat(actual).containsExactlyInAnyOrder(expected);
        } finally {
            manager.afterTestClass();
        }
        assertThat(context.isActive()).isFalse();
    }
}
