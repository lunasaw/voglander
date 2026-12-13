package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContextManager;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import io.github.lunasaw.voglander.config.CacheTestConfig;
import io.github.lunasaw.voglander.config.TestRedisConfig;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Startup is mandatory. Keep each flag separate so one failing controller cannot conceal a second blocker. */
class ApifoxPluginIT {
    @TempDir static Path directory;

    @ActiveProfiles("test")
    @Import({CacheTestConfig.class, TestRedisConfig.class})
    @DirtiesContext
    static class Candidate {
        @DynamicPropertySource
        static void isolate(DynamicPropertyRegistry registry) {
            PairedHttpSupport.isolate(registry, directory);
        }
    }

    @SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "voglander.vision.plugins.task-planning-enabled=true")
    static class Planning extends Candidate {}

    @SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "voglander.vision.plugins.event-read-enabled=true")
    static class Events extends Candidate {}

    @SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "voglander.vision.plugins.evidence-read-enabled=true")
    static class Evidence extends Candidate {}

    @Test
    void taskPlanning() throws Exception {
        check(Planning.class, "taskPlanning", "task-planning", "caps", "catalog", "list", "created", "detail");
    }

    @Test
    void eventRead() throws Exception {
        check(Events.class, "eventRead", "event-read", "events", "stream");
    }

    @Test
    void evidenceRead() throws Exception {
        check(Evidence.class, "evidenceRead", "evidence-read", "available", "grant", "clip");
    }

    private void check(Class<?> candidate, String name, String flag, String... routes) throws Exception {
        var contract = new ContractHttp(0);
        List<String> keys = List.of(routes).stream().map(id -> "pair:plugin:" + id).toList();
        var active = new HashSet<String>();
        var manager = new TestContextManager(candidate);
        try {
            manager.beforeTestClass();
            var context = manager.getTestContext().getApplicationContext();
            var mappings = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
            mappings.getHandlerMethods().forEach((mapping, handler) -> {
                for (var method : mapping.getMethodsCondition().getMethods()) {
                    for (var path : mapping.getPatternValues()) active.add(method.name() + " " + path);
                }
            });
        } finally {
            manager.afterTestClass();
            contract.registration(name, flag, keys, active);
        }
        assertFalse(active.isEmpty(), "ApplicationWeb did not register any routes");
    }
}
