package io.github.lunasaw.voglander.web.api.device.map;

import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.web.api.pubcheck.HealthCheckController;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ResourcesConfig;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.RepeatSubmitInterceptor;

class DeviceMapHttpStatusTest {
    private static final String ROOT = "/api/v1/device-map";
    private static final String POSITION = ROOT + "/position-at";
    private static final String DEVICE = "34020000001320007801";
    private static final String SOURCE = "synthetic-map-source";
    private static final String MILLIS = "1750298426531";
    private static final String VIEWER = "synthetic-map-viewer";
    private static final String ADMIN_TOKEN = "synthetic-map-admin";
    private static final String ADMIN = "Bearer " + ADMIN_TOKEN;

    // Imported only by this isolated MVC context, never scanned by ApplicationWeb.
    @EnableWebMvc
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import({DeviceMapController.class, HealthCheckController.class, ControllerExceptionLogAspect.class,
        GlobalExceptionHandler.class, ResourcesConfig.class, JwtAuthInterceptor.class})
    static class Web {
        @Bean AuthService auth() {
            var auth = mock(AuthService.class);
            when(auth.getUserByToken(VIEWER)).thenReturn(user(27L));
            when(auth.getUserByToken(ADMIN_TOKEN)).thenReturn(user(1L));
            return auth;
        }

        private static UserDTO user(long id) {
            var user = new UserDTO();
            user.setId(id);
            user.setStatus(1);
            return user;
        }

        @Bean RepeatSubmitInterceptor repeatSubmit() { return mock(RepeatSubmitInterceptor.class, CALLS_REAL_METHODS); }
        @Bean DevicePositionQueryManager data() { return mock(DevicePositionQueryManager.class); }
        @Bean AmapBusinessSettings settings() { return mock(AmapBusinessSettings.class); }
        @Bean ImageCollectionRegionService bindings() { return mock(ImageCollectionRegionService.class); }
        @Bean TianyanRegionCatalog regions() { return mock(TianyanRegionCatalog.class); }
    }

    @Test
    void mapIsDisabledByDefault() {
        try (var context = context(false)) {
            assertTrue(context.getBeansOfType(DeviceMapController.class).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {ROOT, POSITION})
    void anonymousAndInvalidLoginsAreRejectedBeforeMapAccess(String path) throws Exception {
        try (var context = context(true)) {
            var mvc = webAppContextSetup(context).build();
            mvc.perform(request(path)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
            mvc.perform(request(path).header("Authorization", "Bearer synthetic-map-expired"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
            verifyMapNotRead(context);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {ROOT, POSITION})
    void viewerIsForbiddenWithoutLoggingCredentialsOrQuery(String path) throws Exception {
        try (var context = context(true)) {
            var mvc = webAppContextSetup(context).build();
            try (var events = new WebLogs()) {
                // Exercise both logger paths first. A broken capture must not pass the redaction check.
                LoggerFactory.getLogger(ControllerExceptionLogAspect.class).error("aspect control");
                LoggerFactory.getLogger(GlobalExceptionHandler.class).error("handler control");
                assertEquals(2, events.list.size());
                events.list.clear();

                var response = mvc.perform(request(path).header("Authorization", "Bearer " + VIEWER))
                    .andReturn().getResponse();
                var body = JSON.parseObject(response.getContentAsByteArray());
                assertAll(
                    () -> assertEquals(403, response.getStatus()),
                    () -> assertEquals("no-store", response.getHeader("Cache-Control")),
                    () -> assertEquals(403, body.getInteger("code")),
                    () -> assertTrue(Map.of("code", 403, "msg", "无权限执行此操作").equals(body)),
                    () -> assertFalse(events.list.stream().anyMatch(event -> event.getThrowableProxy() != null),
                        "Denial logged a stack trace"),
                    () -> assertFalse(events.list.stream().map(ILoggingEvent::getFormattedMessage)
                        .anyMatch(message -> message.contains(VIEWER)), "Denial logged credentials"),
                    () -> assertFalse(events.list.stream().map(ILoggingEvent::getFormattedMessage)
                        .anyMatch(message -> message.contains(SOURCE) || message.contains(MILLIS)), "Denial logged a query"),
                    () -> verifyMapNotRead(context));
            }
        }
    }

    @Test
    void administratorReadsOverviewAndPresentOrMissingPosition() throws Exception {
        try (var context = context(true)) {
            var mvc = webAppContextSetup(context).build();
            when(context.getBean(AmapBusinessSettings.class).current())
                .thenReturn(new AmapBusinessSettings.Config("", "", false));
            var position = new DevicePositionQueryManager.MapPosition(DEVICE, "Synthetic Map A", 1, null,
                new DevicePositionQueryManager.Coordinates(121.43, 31.20), null, null, false, null);
            when(context.getBean(DevicePositionQueryManager.class).receivedBy(eq(DEVICE), eq(Long.parseLong(MILLIS)), any()))
                .thenReturn(position).thenReturn(null);

            mvc.perform(get(ROOT).header("Authorization", ADMIN)).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.devices").isArray());
            mvc.perform(request(POSITION).header("Authorization", ADMIN)).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.deviceId").value(DEVICE));
            mvc.perform(request(POSITION).header("Authorization", ADMIN)).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    @Test
    void sharedMapPinsSurviveBaseMapRecovery() throws Exception {
        var missing = SharedApifox.response("pair:align:17899958", "GET", ROOT);
        var loaded = SharedApifox.response("pair:align:17899959", "GET", ROOT);
        var data = JSON.parseObject(loaded.body()).getJSONObject("data");
        assertFalse(data.getString("webKey").isBlank());
        assertEquals("", JSON.parseObject(missing.body()).getJSONObject("data").getString("webKey"));
        var rows = data.getJSONArray("devices").toList(JSONObject.class).stream()
            .map(pin -> new DevicePositionQueryManager.MapPosition(pin.getString("deviceId"), pin.getString("name"),
                pin.getIntValue("status"), null, new DevicePositionQueryManager.Coordinates(
                    pin.getJSONArray("raw").getDoubleValue(0), pin.getJSONArray("raw").getDoubleValue(1)),
                null, null, false, null)).toList();
        assertEquals(2, rows.size());
        try (var context = context(Map.of("voglander.device-map.enabled", "true",
                "voglander.device-map.coordinate-system", data.getString("coordinateSystem")))) {
            var mvc = webAppContextSetup(context).build();
            when(context.getBean(DevicePositionQueryManager.class).overview(any())).thenReturn(rows);
            when(context.getBean(AmapBusinessSettings.class).current())
                .thenReturn(new AmapBusinessSettings.Config("", "", false))
                .thenReturn(new AmapBusinessSettings.Config(data.getString("webKey"), "a".repeat(32), true));
            for (var expected : List.of(missing, loaded)) {
                var result = mvc.perform(request(ROOT).header("Authorization", ADMIN))
                    .andExpect(status().is(expected.status()))
                    .andExpect(jsonPath("$.data.devices[*].protocol").value(contains("GB28181", "GB28181")))
                    .andExpect(jsonPath("$.data.devices[*].startupExample").value(contains(false, false)))
                    .andReturn().getResponse();
                // Keep order and every declared field. Pins also carry optional history and regions.
                JSONAssert.assertEquals(expected.body(), result.getContentAsString(StandardCharsets.UTF_8),
                    JSONCompareMode.STRICT_ORDER);
            }
        }
    }

    @Test
    void healthCheckStillUsesTheControllerAspect() throws Exception {
        try (var context = context(true)) {
            assertTrue(AopUtils.isAopProxy(context.getBean(HealthCheckController.class)));
            webAppContextSetup(context).build().perform(get("/api/v1/check").header("Authorization", "Bearer " + VIEWER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        }
    }

    static Stream<RuntimeException> settingsFailures() {
        var problem = AmapProblem.AMAP_SETTINGS_UNREADABLE;
        return Stream.of(new AmapProblem.Failure(problem, problem.status), new IllegalStateException("settings unavailable"));
    }

    @ParameterizedTest
    @MethodSource("settingsFailures")
    void settingsFailureIsNotMisreportedAsPermissionDenial(RuntimeException failure) throws Exception {
        try (var context = context(true); var events = new WebLogs()) {
            when(context.getBean(AmapBusinessSettings.class).current()).thenThrow(failure);
            webAppContextSetup(context).build().perform(get(ROOT).header("Authorization", ADMIN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(500));
            assertTrue(events.list.stream().anyMatch(event ->
                GlobalExceptionHandler.class.getName().equals(event.getLoggerName()) && event.getThrowableProxy() != null));
            assertFalse(events.list.stream().anyMatch(event -> event.getFormattedMessage().contains(ADMIN_TOKEN)
                || event.getThrowableProxy() != null && ThrowableProxyUtil.asString(event.getThrowableProxy()).contains(ADMIN_TOKEN)),
                "Settings failure logged credentials");
        }
    }

    /** Keep even a failing redaction test out of the application's file appenders. */
    private static class WebLogs extends ListAppender<ILoggingEvent> implements AutoCloseable {
        private final Logger logger = (Logger) LoggerFactory.getLogger("io.github.lunasaw.voglander.web");
        private final boolean additive = logger.isAdditive();

        WebLogs() {
            start();
            logger.addAppender(this);
            logger.setAdditive(false);
        }

        @Override
        public void close() {
            logger.detachAppender(this);
            logger.setAdditive(additive);
            stop();
        }
    }

    private static MockHttpServletRequestBuilder request(String path) {
        var request = get(path).servletPath(path);
        return POSITION.equals(path) ? request.param("source", SOURCE).param("millis", MILLIS) : request;
    }

    private static void verifyMapNotRead(AnnotationConfigWebApplicationContext context) {
        verifyNoInteractions(context.getBean(DevicePositionQueryManager.class), context.getBean(AmapBusinessSettings.class),
            context.getBean(ImageCollectionRegionService.class), context.getBean(TianyanRegionCatalog.class));
    }

    private static AnnotationConfigWebApplicationContext context(boolean enabled) {
        return context(enabled ? Map.of("voglander.device-map.enabled", "true",
            "voglander.device-map.evidence-bindings", SOURCE + "=" + DEVICE) : Map.of());
    }

    private static AnnotationConfigWebApplicationContext context(Map<String, Object> properties) {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated", properties));
        context.register(Web.class);
        context.refresh();
        clearInvocations(context.getBean(DevicePositionQueryManager.class), context.getBean(AmapBusinessSettings.class),
            context.getBean(ImageCollectionRegionService.class), context.getBean(TianyanRegionCatalog.class));
        return context;
    }
}
