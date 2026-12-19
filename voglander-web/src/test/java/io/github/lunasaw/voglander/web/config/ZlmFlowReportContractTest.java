package io.github.lunasaw.voglander.web.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.auth.ZlmHookAuthService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.impl.VoglanderZlmHookServiceImpl;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.StreamProxyManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.service.stream.ZlmFlowMetrics;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.filter.TraceFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import io.github.lunasaw.zlm.hook.controller.ZlmHookController;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.servlet.WebMvcEndpointManagementContextConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsEndpointAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ZlmFlowReportContractTest {
    private static final String ROUTE = "/index/hook/on_flow_report";
    private static final String PREFIX = "voglander.zlm.flow-report.";
    private static final String ENABLED = PREFIX + "enabled=true";
    private static final String METRIC = "zlm.flow.";
    // Exact SDK and binding-error response bytes observed on the pre-change MockMvc stack.
    private static final String OK = "dbd237496257d386dd7f9d97d870774d06f1fe2d02373460a509185732f07591";
    private static final List<String> BINDING_ERRORS = List.of(
        "c375214970e3f850de2cc1f646b413f512f1bb71b9612eac87cb926816d942ab",
        "c375214970e3f850de2cc1f646b413f512f1bb71b9612eac87cb926816d942ab",
        "895789ac50fb0b4e86553c7957f92f46c2a6f75abb0b3d4065610b74bb49f071",
        "e6a4ab8c152ab43cb498bf332f8cc4583537c1312b72a2c6c5795e9ab599ebce");

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ZlmHookController.class, ZlmRequestBindingConfig.class, ResourcesConfig.class,
        JwtAuthInterceptor.class, SameUrlDataInterceptor.class, VoglanderZlmHookServiceImpl.class,
        ZlmFlowReportAdvice.class, ZlmFlowMetrics.class, GlobalExceptionHandler.class})
    static class HookContext {}

    private final Queue<Runnable> pending = new ConcurrentLinkedQueue<>();
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final MediaSessionManager sessions = mock(MediaSessionManager.class);
    private final StreamProxyManager proxies = mock(StreamProxyManager.class);
    private final ZlmHookAuthService hooks = mock(ZlmHookAuthService.class);
    private final AuthService auth = mock(AuthService.class);
    private final RedisCache redis = mock(RedisCache.class);
    private final WebApplicationContextRunner base = new WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(EndpointAutoConfiguration.class, WebEndpointAutoConfiguration.class,
            WebMvcEndpointManagementContextConfiguration.class, MetricsEndpointAutoConfiguration.class))
        .withUserConfiguration(HookContext.class)
        .withInitializer(ctx -> {
            var beans = ctx.getBeanFactory();
            beans.registerSingleton("mediaNodeManager", nodes);
            beans.registerSingleton("mediaSessionManager", sessions);
            beans.registerSingleton("streamProxyManager", proxies);
            beans.registerSingleton("zlmHookAuthService", hooks);
            beans.registerSingleton("authService", auth);
            beans.registerSingleton("redisCache", redis);
        })
        .withBean(DispatcherServlet.class, DispatcherServlet::new)
        .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .withBean("zlmTaskExecutor", AsyncTaskExecutor.class, () -> pending::add)
        .withPropertyValues("zlm.enable=true", "zlm.hook-enable=true", "token.header=Authorization",
            "management.endpoints.web.exposure.include=metrics");
    private final WebApplicationContextRunner context = base.withPropertyValues(
        PREFIX + "nodes[0].server-id=flow-qa-a", PREFIX + "nodes[0].alias=north",
        PREFIX + "nodes[1].server-id=flow-qa-b", PREFIX + "nodes[1].alias=south");

    @Test
    void disabledKeepsResponsesWithoutLookupsOrRawLogs() {
        context.run(ctx -> {
            var mvc = mvc(ctx);
            replay(mvc);
            verifyNoInteractions(nodes);
            expectNoMetrics(mvc);
        });
    }

    @Test
    void enabledSeparatesNodeAndDirectionAndRejectsInvalidReports() {
        context.withPropertyValues(ENABLED).run(ctx -> {
            var mvc = mvc(ctx);
            when(nodes.getDTOByServerId("flow-qa-a")).thenReturn(node("flow-qa-a"));
            when(nodes.getDTOByServerId("flow-qa-b")).thenReturn(node("flow-qa-b"));
            replay(mvc);
            checkFlow(mvc, "north", "down", 2, 1024, 6);
            checkFlow(mvc, "north", "up", 1, 257, 11);
            checkFlow(mvc, "south", "up", 2, 2147484671L, 18);
            checkFlow(mvc, "south", "down", 1, 0, 0);
            check(mvc, "rejected", 17, "reason:invalid");
            check(mvc, "rejected", 1, "reason:unknown_node");
            var meters = ctx.getBean(SimpleMeterRegistry.class).getMeters();
            assertThat(meters).hasSize(14);
            for (var meter : meters) {
                var id = meter.getId();
                if (id.getName().equals("zlm.flow.rejected")) {
                    assertThat(id.getTags()).extracting(Tag::getKey).containsExactly("reason");
                    assertThat(id.getTag("reason")).isIn("invalid", "unknown_node");
                } else {
                    assertThat(id.getTags()).extracting(Tag::getKey).containsExactlyInAnyOrder("media_node", "direction");
                    assertThat(id.getTag("media_node")).isIn("north", "south");
                    assertThat(id.getTag("direction")).isIn("up", "down");
                }
            }
            verify(nodes, times(3)).getDTOByServerId("flow-qa-a");
            verify(nodes, times(3)).getDTOByServerId("flow-qa-b");
            verifyNoMoreInteractions(nodes);
        });
    }

    @Test
    void explicitOffSkipsBindingTheAllowList() {
        base.withPropertyValues(PREFIX + "enabled=false").run(ctx -> {
            var mvc = mvc(ctx);
            send(mvc, requests(9185265, 13).get(0), OK);
            pending.remove().run();
            verifyNoInteractions(nodes);
            expectNoMetrics(mvc);
        });
    }

    @Test
    void invalidConfigurationDoesNotBlockHooksOrCreateNodeTags() throws Exception {
        String request = requests(9185265, 13).get(0);
        for (var invalid : List.of(base, base.withPropertyValues(nodeSettings(65)),
            context.withPropertyValues(PREFIX + "nodes[1].alias=north"),
            context.withPropertyValues(PREFIX + "nodes[1].server-id=flow-qa-a"),
            context.withPropertyValues(PREFIX + "nodes[0].alias=flow-qa-a"),
            context.withPropertyValues(PREFIX + "nodes[0].alias=invalid/label"))) {
            invalid.withPropertyValues(ENABLED).run(ctx -> {
                var mvc = mvc(ctx);
                send(mvc, request, OK);
                pending.remove().run();
                check(mvc, "rejected", 1, "reason:configuration");
                assertThat(ctx.getBean(SimpleMeterRegistry.class).getMeters()).hasSize(1);
                verifyNoInteractions(nodes);
            });
        }
    }

    @Test
    void fullAllowListDoesNotQueryUnmappedNodesOrGrowRejectionTags() {
        base.withPropertyValues(nodeSettings(64)).withPropertyValues(ENABLED).run(ctx -> {
            var mvc = mvc(ctx);
            var reports = requests(9185265, 13);
            when(nodes.getDTOByServerId("flow-qa-a")).thenReturn(node("flow-qa-a"));
            send(mvc, reports.get(0), OK);
            pending.remove().run();
            for (int i = 0; i < 16; i++) {
                send(mvc, reports.get(i % 2 == 0 ? 3 : 8), OK);
                pending.remove().run();
            }
            checkFlow(mvc, "alias-63", "down", 1, 512, 3);
            check(mvc, "rejected", 16, "reason:unknown_node");
            assertThat(ctx.getBean(SimpleMeterRegistry.class).getMeters()).hasSize(4);
            verify(nodes).getDTOByServerId("flow-qa-a");
            verifyNoMoreInteractions(nodes);
        });
    }

    private static String[] nodeSettings(int count) {
        var settings = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            String id = i == count - 1 ? "flow-qa-a" : "node-" + i;
            settings.add(PREFIX + "nodes[" + i + "].server-id=" + id);
            settings.add(PREFIX + "nodes[" + i + "].alias=alias-" + i);
        }
        return settings.toArray(String[]::new);
    }

    @Test
    void rechecksManagedNodeOnEveryReportAndRecoversAfterLookupFailure() {
        context.withPropertyValues(ENABLED).run(ctx -> {
            var mvc = mvc(ctx);
            var request = requests(9185265, 13).get(0);
            var disabled = node("flow-qa-a");
            disabled.setEnabled(false);
            var noHook = node("flow-qa-a");
            noHook.setHookEnabled(false);
            var removed = node("flow-qa-a");
            removed.setId(null);
            when(nodes.getDTOByServerId("flow-qa-a")).thenReturn(null, node("different"), disabled, noHook, removed)
                .thenThrow(new IllegalStateException("FLOW_CANARY_436")).thenReturn(node("flow-qa-a"));
            try (var logs = new Logs()) {
                for (int i = 0; i < 6; i++) {
                    send(mvc, request, OK);
                    pending.remove().run();
                }
                check(mvc, "rejected", 5, "reason:node_unavailable");
                check(mvc, "rejected", 1, "reason:lookup_failed");
                assertThat(ctx.getBean(SimpleMeterRegistry.class).getMeters()).hasSize(2);
                send(mvc, request, OK);
                pending.remove().run();
                checkFlow(mvc, "north", "down", 1, 512, 3);
                logs.checkRedaction();
            }
            verify(nodes, times(7)).getDTOByServerId("flow-qa-a");
            verifyNoInteractions(auth, redis, sessions, proxies, hooks);
        });
    }

    @Test
    void registryFailureDoesNotLeakOrAffectTheNextReport() {
        context.withPropertyValues(ENABLED).run(ctx -> {
            var mvc = mvc(ctx);
            var request = requests(9185265, 13).get(0);
            var failFirst = new AtomicBoolean(true);
            ctx.getBean(SimpleMeterRegistry.class).config().meterFilter(new MeterFilter() {
                @Override
                public MeterFilterReply accept(Meter.Id id) {
                    if (id.getName().equals("zlm.flow.reports") && failFirst.getAndSet(false)) {
                        throw new IllegalStateException("FLOW_CANARY_436");
                    }
                    return MeterFilterReply.NEUTRAL;
                }
            });
            when(nodes.getDTOByServerId("flow-qa-a")).thenReturn(node("flow-qa-a"));
            try (var logs = new Logs()) {
                send(mvc, request, OK);
                pending.remove().run();
                assertThat(failFirst.get()).isFalse();
                expectNoMetrics(mvc);
                send(mvc, request, OK);
                pending.remove().run();
                checkFlow(mvc, "north", "down", 1, 512, 3);
                logs.checkRedaction();
                assertThat(logs.list).anyMatch(event ->
                    event.getFormattedMessage().equals("ZLM flow statistics could not be recorded"));
            }
        });
    }

    @Test
    void simultaneousCallbacksAccumulateWithoutMixingAliasesOrDirections() {
        context.withPropertyValues(ENABLED).run(ctx -> {
            var mvc = mvc(ctx);
            var reports = requests(9185265, 13);
            when(nodes.getDTOByServerId("flow-qa-a")).thenReturn(node("flow-qa-a"));
            when(nodes.getDTOByServerId("flow-qa-b")).thenReturn(node("flow-qa-b"));
            int concurrency = 8;
            var barrier = new CyclicBarrier(concurrency);
            var workers = Executors.newFixedThreadPool(concurrency);
            try {
                var tasks = new ArrayList<Future<?>>();
                for (int i = 0; i < 32; i++) {
                    String input = reports.get(i % 2 == 0 ? 0 : 3);
                    tasks.add(workers.submit(() -> {
                        send(mvc, input, OK);
                        barrier.await(10, TimeUnit.SECONDS);
                        pending.remove().run();
                        return null;
                    }));
                }
                for (var task : tasks) task.get(20, TimeUnit.SECONDS);
            } finally {
                workers.shutdownNow();
                assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(pending).isEmpty();
            checkFlow(mvc, "north", "down", 16, 16 * 512, 16 * 3);
            checkFlow(mvc, "south", "up", 16, 16L * Integer.MAX_VALUE, 16 * 17);
            assertThat(ctx.getBean(SimpleMeterRegistry.class).getMeters()).hasSize(6);
            verifyNoInteractions(auth, redis, sessions, proxies, hooks);
        });
    }

    private void replay(MockMvc mvc) throws Exception {
        try (var logs = new Logs()) {
            var normal = requests(9185265, 13);
            var edges = requests(9185429, 15);
            for (String input : normal) send(mvc, input, OK);
            for (int i = 0; i < edges.size(); i++) {
                send(mvc, edges.get(i), i < BINDING_ERRORS.size() ? BINDING_ERRORS.get(i) : OK);
            }
            assertThat(pending).hasSize(24);
            verifyNoInteractions(nodes);
            expectNoMetrics(mvc);
            while (!pending.isEmpty()) pending.remove().run();
            verifyNoInteractions(auth, redis, sessions, proxies, hooks);
            logs.checkRedaction();
        }
    }

    private static final class Logs extends ListAppender<ILoggingEvent> implements AutoCloseable {
        private final Logger logger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);

        Logs() {
            start();
            logger.addAppender(this);
        }

        void checkRedaction() {
            var dispatches = list.stream().filter(e -> e.getLoggerName().equals(ZlmHookController.class.getName())
                && e.getFormattedMessage().startsWith("onFlowReport::param = ")).toList();
            assertThat(dispatches).isNotEmpty();
            for (var dispatch : dispatches) {
                String payload = dispatch.getFormattedMessage().substring("onFlowReport::param = ".length());
                assertThat(JSON.parseObject(payload)).isEmpty();
            }
            for (var event : list) {
                String text = event.getFormattedMessage()
                    + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy()));
                assertThat(text).doesNotContain("FLOW_CANARY_436", "192.0.2.19", "flow-case-id",
                    "isolated-flow", "flow-qa-", "__defaultVhost__", "12001", "2147483648");
            }
        }

        @Override
        public void close() {
            logger.detachAppender(this);
            stop();
        }
    }

    private static MockMvc mvc(WebApplicationContext ctx) {
        return MockMvcBuilders.webAppContextSetup(ctx).addFilters(new TraceFilter(), new RepeatableFilter()).build();
    }

    private static MediaNodeDTO node(String id) {
        var node = new MediaNodeDTO();
        node.setId(1L);
        node.setServerId(id);
        node.setEnabled(true);
        node.setHookEnabled(true);
        return node;
    }

    private static List<String> requests(int scenario, int count) throws Exception {
        var base = Path.of("scripts/backend-regression/zlm-flow");
        if (!Files.isDirectory(base)) base = Path.of("..").resolve(base);
        var bodies = JSON.parseArray(Files.readString(base.resolve("requests-" + scenario + ".json")), String.class);
        assertThat(bodies).hasSize(count);
        return bodies;
    }

    private static void send(MockMvc mvc, String body, String expectedSha) throws Exception {
        var response = mvc.perform(post(ROUTE).contentType("application/json").content(body))
            .andExpect(status().isOk()).andExpect(content().contentType("application/json;charset=UTF-8"))
            .andExpect(jsonPath("$.code").value(OK.equals(expectedSha) ? 0 : 500))
            .andReturn().getResponse();
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(response.getContentAsByteArray());
        assertThat(HexFormat.of().formatHex(bytes)).isEqualTo(expectedSha);
    }

    private static void expectNoMetrics(MockMvc mvc) throws Exception {
        mvc.perform(get("/actuator/metrics")).andExpect(status().isOk()).andExpect(jsonPath("$.names").isEmpty());
    }

    private static void checkFlow(MockMvc mvc, String alias, String direction, int reports, long bytes, long seconds)
        throws Exception {
        String[] tags = {"media_node:" + alias, "direction:" + direction};
        check(mvc, "reports", reports, tags);
        check(mvc, "bytes", bytes, tags);
        check(mvc, "seconds", seconds, tags);
    }

    private static void check(MockMvc mvc, String metric, long expected, String... tags) throws Exception {
        mvc.perform(get("/actuator/metrics/" + METRIC + metric).param("tag", tags))
            .andExpect(status().isOk()).andExpect(jsonPath("$.measurements[0].value").value((double) expected));
    }
}
