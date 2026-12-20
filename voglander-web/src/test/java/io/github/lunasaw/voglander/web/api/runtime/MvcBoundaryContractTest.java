package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.LoginDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeptManager;
import io.github.lunasaw.voglander.manager.manager.MenuManager;
import io.github.lunasaw.voglander.manager.manager.RoleManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.DeptService;
import io.github.lunasaw.voglander.manager.service.MenuService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.entity.DeptDO;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.repository.entity.RoleDO;
import io.github.lunasaw.voglander.repository.entity.UserDO;
import io.github.lunasaw.voglander.repository.entity.UserRoleDO;
import io.github.lunasaw.voglander.repository.mapper.MenuMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMapper;
import io.github.lunasaw.voglander.repository.mapper.UserMapper;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.tianyan.TianyanActors;
import io.github.lunasaw.voglander.web.api.HomeController;
import io.github.lunasaw.voglander.web.api.auth.AuthController;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.web.api.business.runtime.RuntimeSettingsController;
import io.github.lunasaw.voglander.web.api.business.sample.StartupSamplesController;
import io.github.lunasaw.voglander.web.api.business.sip.SipBusinessSettings;
import io.github.lunasaw.voglander.web.api.business.sip.SipBusinessSettingsController;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysis;
import io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysisController;
import io.github.lunasaw.voglander.web.api.common.EnumController;
import io.github.lunasaw.voglander.web.api.dept.DeptController;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettingsController;
import io.github.lunasaw.voglander.web.api.device.map.AmapProxyController;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionSettingsController;
import io.github.lunasaw.voglander.web.api.live.controller.CloudRecordingController;
import io.github.lunasaw.voglander.web.api.menu.MenuController;
import io.github.lunasaw.voglander.web.api.onvif.OnvifNetworkSettings;
import io.github.lunasaw.voglander.web.api.onvif.OnvifNetworkSettingsController;
import io.github.lunasaw.voglander.web.api.pubcheck.HealthCheckController;
import io.github.lunasaw.voglander.web.api.role.RoleController;
import io.github.lunasaw.voglander.web.api.sse.controller.SseController;
import io.github.lunasaw.voglander.web.api.user.UserController;
import io.github.lunasaw.voglander.web.assembler.DeptWebAssembler;
import io.github.lunasaw.voglander.web.assembler.MenuWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ProtocolLabRuntimeSettings;
import io.github.lunasaw.voglander.web.config.ResourcesConfig;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiConsumer;
import javax.sql.DataSource;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Frozen Apifox v4 requests. Guard checks and business write/read checks are separate. */
class MvcBoundaryContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AuthService auth = mock(AuthService.class);
    private final Map<String, String> vars = new HashMap<>();
    private final JsonNode groups;
    private final Set<String> called = new TreeSet<>();
    private final Set<String> routes = new TreeSet<>();

    MvcBoundaryContractTest() throws Exception {
        byte[] bytes = Files.readAllBytes(source("scripts/backend-regression/mvc-287.json"));
        assertEquals("fcc1c18a0ada793ff752c59020c9050b661c11d5b48c4be746bb3c20ca18423d",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        groups = JSON.readTree(bytes).required("groups");
        vars.put("bizStamp", "89210021");
        vars.put("qaNonce", "287001");
    }

    private static Path source(String file) {
        return Files.exists(Path.of(file)) ? Path.of(file) : Path.of("..", file);
    }

    private String expand(String raw) {
        for (var v : vars.entrySet()) raw = raw.replace("{{" + v.getKey() + "}}", v.getValue());
        assertFalse(raw.contains("{{"), "unresolved request variable");
        return raw;
    }

    private MockHttpServletResponse perform(MockMvc mvc, JsonNode step) throws Exception {
        String id = step.required("id").asText();
        String route = step.required("route").asText();
        String method = route.split(" ", 2)[0];
        URI uri = URI.create(expand(step.required("path").asText()));
        var request = request(HttpMethod.valueOf(method), uri);
        if (!uri.getPath().endsWith("/")) request.servletPath(uri.getPath());
        if (step.has("actor")) request.header("Authorization", "Bearer " + expand("{{" + step.get("actor").asText() + "}}"));
        if (step.has("range")) request.header("Range", step.get("range").asText());
        if (step.has("body")) request.contentType("application/json").content(expand(step.get("body").asText()));
        if (step.has("contentType")) request.contentType(step.get("contentType").asText());
        var result = mvc.perform(request).andReturn();
        assertInstanceOf(HandlerMethod.class, result.getHandler(), id);
        assertEquals(route, method + " " + result.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE), id);
        assertEquals(step.get("http").asInt(), result.getResponse().getStatus(), id + " " + route);
        if (step.has("noStore")) assertEquals("no-store", result.getResponse().getHeader("Cache-Control"), id);
        assertTrue(called.add(id), id);
        routes.add(route);
        return result.getResponse();
    }

    private JsonNode call(MockMvc mvc, JsonNode step) throws Exception {
        var response = perform(mvc, step);
        String id = step.required("id").asText();
        assertTrue(response.getContentType().startsWith("application/json"), id);
        var actual = JSON.readTree(response.getContentAsByteArray());
        assertEquals(step.required("code"), actual.required("code"), id);
        if (step.has("message")) assertEquals(step.get("message"), actual.required("msg"), id);
        if (step.has("expected")) assertEquals(step.get("expected"), actual.required("data"), id);
        if (step.has("noData")) assertFalse(actual.has("data"), id);
        if (response.getStatus() >= 400 || step.required("code").asInt() != 0) {
            assertTrue(actual.path("data").isMissingNode() || actual.path("data").isNull(), id);
            assertFalse(actual.toString().matches("(?is).*\"(accessToken|refreshToken|password|secret|authorization|stackTrace|exception|ticket)\"\\s*:.*"), id);
        }
        return actual;
    }

    private void complete(int steps, int distinctRoutes) {
        assertEquals(steps, called.size());
        assertEquals(distinctRoutes, routes.size());
    }

    private static Object advised(Object target) {
        var proxy = new AspectJProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        return proxy.getProxy();
    }

    private static MockMvc mvc(Object... controllers) {
        return MockMvcBuilders.standaloneSetup(controllers).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private ProtocolLabRuntimeSettings lab(RuntimeSettingsManager settings) {
        var beans = new DefaultListableBeanFactory();
        return new ProtocolLabRuntimeSettings(auth, beans.getBeanProvider(io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService.class),
            beans.getBeanProvider(io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabKeepaliveScheduler.class),
            beans.getBeanProvider(io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient.class),
            false, ".", settings);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ProtocolLabRuntimeSettings.class, ResourcesConfig.class, SameUrlDataInterceptor.class, JwtAuthInterceptor.class, GlobalExceptionHandler.class})
    static class ProtectedRoutes implements WebMvcConfigurer {
        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(new HandlerInterceptor() {
                @Override
                public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                    return fail("Anonymous request crossed the authorization boundary: " + request.getRequestURI());
                }
            }).order(Integer.MAX_VALUE);
        }
    }

    // Only the mapping and interceptor chain are exercised here. Fail before invoking any handler.
    private static Object protectedHandler(String name) throws Exception {
        assertTrue(name.startsWith("io.github.lunasaw.voglander.web.api."));
        var type = Class.forName(name);
        var ctor = Arrays.stream(type.getDeclaredConstructors())
            .max(java.util.Comparator.comparingInt(java.lang.reflect.Constructor::getParameterCount)).orElseThrow();
        Object[] args = Arrays.stream(ctor.getParameters()).map(p -> {
            if (p.getType() == String.class) return p.getName().equals("datum") ? "UNKNOWN" : "";
            if (p.getType() == int.class) return 0;
            if (p.getType() == boolean.class) return false;
            return null;
        }).toArray();
        return BeanUtils.instantiateClass(ctor, args);
    }

    @Test
    void anonymousRequestsStopBeforeDispatchAcrossRegisteredGuards() throws Exception {
        JsonNode locations = JSON.readTree(source("scripts/governance/api/baseline.json").toFile()).required("locations");
        Map<String, Object> controllers = new LinkedHashMap<>();
        List<JsonNode> steps = new ArrayList<>();
        for (String group : List.of("jwt", "lab")) {
            for (JsonNode step : groups.required(group)) {
                String name = locations.required(step.required("route").asText()).required("controller").asText();
                if (!controllers.containsKey(name)) controllers.put(name, protectedHandler(name));
                steps.add(step);
            }
        }
        var redis = mock(RedisCache.class);
        var settings = mock(RuntimeSettingsManager.class);
        new WebApplicationContextRunner().withUserConfiguration(ProtectedRoutes.class)
            .withPropertyValues("token.header=Authorization")
            .withInitializer(ctx -> {
                var beans = ctx.getBeanFactory();
                beans.registerSingleton("authService", auth);
                beans.registerSingleton("redisCache", redis);
                beans.registerSingleton("runtimeSettings", settings);
                controllers.forEach(beans::registerSingleton);
            }).run(ctx -> {
                var entry = MockMvcBuilders.webAppContextSetup(ctx).build();
                for (var step : steps) call(entry, step);
                complete(259, 259);
                verifyNoInteractions(auth, settings, redis);
            });
    }

    @Test
    void rejectSettingsBeforeReadingOrReplacingConfiguration() throws Exception {
        var runtime = mock(RuntimeSettingsManager.class);
        var protocol = lab(runtime);
        var sip = mock(SipBusinessSettings.class);
        var onvif = mock(OnvifNetworkSettings.class);
        var startup = mock(StartupAnalysis.class);
        var amap = mock(AmapBusinessSettings.class);
        var regions = mock(ImageCollectionRegionService.class);
        var plugins = mock(PythonPluginManagementSettings.class);
        var entry = mvc(new SipBusinessSettingsController(protocol, sip), new OnvifNetworkSettingsController(auth, onvif),
            new StartupSamplesController(auth), new StartupAnalysisController(auth, startup), protocol,
            new RuntimeSettingsController(protocol, plugins), new AmapBusinessSettingsController(auth, amap, true),
            new ImageCollectionRegionSettingsController(auth, regions));
        for (var step : groups.required("settings")) {
            var result = call(entry, step);
            if (step.get("path").asText().startsWith("/business-settings/amap"))
                assertEquals("ADMIN_REQUIRED", result.required("businessCode").asText());
        }
        verifyNoInteractions(runtime, sip, onvif, startup, amap, regions, plugins);
        complete(20, 20);
    }

    @Test
    void checkPublicRedirectsHealthUnavailableMapsAndAnonymousEvents() throws Exception {
        var db = mock(DataSource.class);
        var connection = mock(Connection.class);
        when(db.getConnection()).thenReturn(connection);
        when(connection.isValid(1)).thenReturn(true);
        var health = new HealthCheckController();
        setField(health, "dataSource", db);
        var events = mock(SseEventBus.class);
        var map = new AmapProxyController("", "");
        var client = mock(java.net.http.HttpClient.class);
        setField(map, "client", client);
        var entry = mvc(new HomeController(), advised(health), map,
            advised(new SseController(events, new AuthenticatedUserResolver(auth))));
        for (var step : groups.required("public")) {
            var path = step.required("path").asText();
            if (path.startsWith("/_AMapService/")) assertEquals(0, perform(entry, step).getContentAsByteArray().length);
            else if (path.equals("/") || path.equals("/home")) assertEquals("/index.html", perform(entry, step).getRedirectedUrl());
            else if (path.endsWith("/health")) assertEquals("UP", call(entry, step).at("/data/components/db/status").asText());
            else assertFalse(call(entry, step).required("msg").asText().isBlank());
        }
        verifyNoInteractions(events, client);
        verify(connection).close();
        complete(8, 8);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ResourcesConfig.class, SameUrlDataInterceptor.class, JwtAuthInterceptor.class, GlobalExceptionHandler.class})
    static class BusinessRoutes implements WebMvcConfigurer {
        @Override
        public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
            // @EnableWebMvc alone lacks Spring Boot's default ISO-8601 serialization.
            for (var converter : converters) {
                if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
                    jackson.getObjectMapper().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
                }
            }
        }
    }

    private AuthController authentication(Map<String, UserDTO> sessions) {
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        admin.setUsername("admin");
        admin.setPermissions(List.of("Device:Cmd:Live"));
        vars.put("qaPassword", UUID.randomUUID().toString());
        when(auth.login(any(LoginDTO.class))).thenAnswer(invocation -> {
            LoginDTO login = invocation.getArgument(0);
            assertEquals(admin.getUsername(), login.getUsername());
            assertTrue(vars.get("qaPassword").equals(login.getPassword()));
            String token = UUID.randomUUID().toString();
            sessions.put(token, admin);
            return token;
        });
        when(auth.getUserByToken(anyString())).thenAnswer(i -> sessions.get(i.getArgument(0, String.class)));
        doAnswer(i -> {
            assertNotNull(sessions.remove(i.getArgument(0, String.class)));
            return null;
        }).when(auth).logout(anyString());
        var controller = new AuthController();
        setField(controller, "authService", auth);
        return controller;
    }

    // Each Apifox workflow owns its session, and later requests consume the actual controller output.
    private void business(String group, Object controller, BiConsumer<String, JsonNode> assertions) {
        Map<String, UserDTO> sessions = new HashMap<>();
        var login = authentication(sessions);
        var redis = mock(RedisCache.class);
        new WebApplicationContextRunner().withUserConfiguration(BusinessRoutes.class)
            .withPropertyValues("token.header=Authorization")
            .withInitializer(ctx -> {
                var beans = ctx.getBeanFactory();
                beans.registerSingleton("authService", auth);
                beans.registerSingleton("redisCache", redis);
                beans.registerSingleton("login", advised(login));
                beans.registerSingleton("business", controller);
            }).run(ctx -> {
                var entry = MockMvcBuilders.webAppContextSetup(ctx).build();
                for (var step : groups.required(group)) {
                    String id = step.get("id").asText();
                    if (step.get("route").asText().startsWith("GET /api/v1/cloud-recordings/file/")) {
                        checkFile(step, perform(entry, step));
                        continue;
                    }
                    var response = call(entry, step);
                    switch (step.get("path").asText()) {
                        case "/auth/login" -> {
                            var token = response.at("/data/accessToken").asText();
                            assertTrue(sessions.containsKey(token), id);
                            vars.put("qaToken", token);
                        }
                        case "/auth/logout" -> {
                            assertEquals("操作成功", response.required("msg").asText(), id);
                            assertEquals(2, response.size(), id);
                            vars.remove("qaToken");
                            assertTrue(sessions.isEmpty(), id);
                        }
                        case "/auth/codes" -> {
                            if (step.has("actor")) assertEquals("Device:Cmd:Live", response.at("/data/0").asText());
                            else assertEquals("请先登录", response.required("msg").asText(), id);
                        }
                        default -> assertions.accept(id, response);
                    }
                }
                assertTrue(sessions.isEmpty());
                verifyNoInteractions(redis);
            });
    }

    @Test
    void loginReadPermissionsAndEnumsThenLogout() {
        business("session", advised(new EnumController()), (id, response) -> {
            if (id.equals("9147818.1")) assertEquals("无效的token", response.required("msg").asText());
            else assertFalse(response.required("data").isEmpty(), id);
        });
        verify(auth, times(5)).getUserByToken(anyString());
        complete(12, 8);
    }

    // A metadata-only recording with the duration, modification time and byte length of the frozen case.
    private static void seedRecording(Path root, JsonNode clip) throws IOException {
        var file = root.resolve(new String(Base64.getUrlDecoder().decode(clip.get("key").asText()), StandardCharsets.UTF_8)).normalize();
        assertTrue(file.startsWith(root));
        var start = Instant.parse(clip.get("startedAt").asText());
        var end = Instant.parse(clip.get("closedAt").asText());
        var binary = ByteBuffer.allocate(clip.get("bytes").asInt());
        binary.putInt(16).put("ftypisom".getBytes(StandardCharsets.US_ASCII)).putInt(0);
        binary.putInt(36).put("moov".getBytes(StandardCharsets.US_ASCII));
        binary.putInt(28).put("mvhd".getBytes(StandardCharsets.US_ASCII)).put(new byte[12]);
        binary.putInt(1000).putInt(Math.toIntExact(Duration.between(start, end).toMillis()));
        Files.createDirectories(file.getParent());
        Files.write(file, binary.array());
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.from(end));
    }

    private void checkFile(JsonNode step, MockHttpServletResponse response) {
        var bytes = response.getContentAsByteArray();
        if (step.get("http").asInt() == 404) {
            assertNull(response.getContentType());
            assertEquals(0, bytes.length);
            return;
        }
        assertEquals("no-referrer", response.getHeader("Referrer-Policy"));
        assertEquals("video/mp4", response.getContentType());
        assertEquals(step.required("length").asInt(), bytes.length);
        assertEquals(Integer.toString(bytes.length), response.getHeader("Content-Length"));
        assertEquals("ftyp", new String(bytes, 4, 4, StandardCharsets.US_ASCII));
        if (step.has("contentRange")) assertEquals(step.get("contentRange").asText(), response.getHeader("Content-Range"));
    }

    @Test
    void cloudRecordingTimelineGrantsAndByteRange(@TempDir Path root) throws Exception {
        for (var clip : groups.at("/archive/7/expected")) seedRecording(root.resolve("record/rtp"), clip);
        var ctor = CloudRecordingService.class.getDeclaredConstructor(Path.class, ZoneId.class, String.class, int.class);
        var service = BeanUtils.instantiateClass(ctor, root, ZoneOffset.UTC, UUID.randomUUID().toString(), 60);
        var now = Instant.parse("2026-01-02T00:00:00Z");
        try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            clock.when(Instant::now).thenReturn(now);
            business("archive", new CloudRecordingController(service), (id, response) -> {
                if (id.equals("9148041.8")) {
                    vars.put("gbClipA", response.at("/data/1/key").asText());
                    vars.put("gbClipB", response.at("/data/0/key").asText());
                }
                if (id.equals("9148041.17") || id.equals("9148041.21")) {
                    assertEquals(1, response.required("data").size());
                    String ticket = response.at("/data/ticket").asText();
                    assertTrue(ticket.matches("[0-9]{10}[.][A-Za-z0-9_-]{43}"));
                    long seconds = Long.parseLong(ticket.substring(0, 10)) - Instant.now().getEpochSecond();
                    assertTrue(seconds >= 860 && seconds <= 901);
                    vars.put(id.endsWith(".17") ? "gbPassA" : "gbPassB", ticket);
                }
            });
        }
        assertNotEquals(vars.get("gbPassA"), vars.get("gbPassB"));
        complete(24, 6);
    }

    private static <T> T wired(T manager) {
        var locks = mock(RedisLockUtil.class);
        when(locks.acquireForWrite(anyString(), eq(5))).thenAnswer(i -> mock(RedisLockUtil.WriteLock.class));
        setField(manager, "redisLockUtil", locks);
        setField(manager, "redisCache", mock(RedisCache.class));
        return manager;
    }

    private static <T> T read(Map<Long, T> rows, Long id, Class<T> type) {
        if (!rows.containsKey(id)) return null;
        T copy = BeanUtils.instantiateClass(type);
        BeanUtils.copyProperties(rows.get(id), copy);
        return copy;
    }

    private static <T> Page<T> page(Map<Long, T> rows) {
        Page<T> page = new Page<>(1, 10, rows.size());
        page.setRecords(new ArrayList<>(rows.values()));
        return page;
    }

    private void remember(String name, JsonNode id) {
        assertTrue(id.asText().matches("[1-9][0-9]*"));
        assertTrue(id.asLong() > 1);
        vars.put(name, id.asText());
    }

    @Test
    void departmentReadAfterCreateRenameAndDelete() {
        var root = new DeptDO();
        root.setId(1L);
        root.setDeptName("Root");
        root.setParentId(0L);
        root.setStatus(1);
        Map<Long, DeptDO> rows = new HashMap<>();
        rows.put(root.getId(), root);
        var store = mock(DeptService.class);
        when(store.getById(anyLong())).thenAnswer(i -> read(rows, i.getArgument(0), DeptDO.class));
        when(store.list(org.mockito.ArgumentMatchers.<LambdaQueryWrapper<DeptDO>>any())).thenAnswer(i -> new ArrayList<>(rows.values()));
        when(store.save(any())).thenAnswer(i -> {
            DeptDO row = i.getArgument(0);
            row.setId(2L);
            assertEquals(root.getId(), row.getParentId());
            return rows.putIfAbsent(row.getId(), row) == null;
        });
        when(store.updateById(any())).thenAnswer(i -> {
            DeptDO row = i.getArgument(0);
            return rows.replace(row.getId(), row) != null;
        });
        when(store.removeById(anyLong())).thenAnswer(i -> rows.remove(i.getArgument(0, Long.class)) != null);
        var manager = wired(new DeptManager());
        setField(manager, "deptService", store);
        var controller = new DeptController();
        setField(controller, "deptManager", manager);
        setField(controller, "deptWebAssembler", new DeptWebAssembler());
        business("department", advised(controller), (id, response) -> {
            var data = response.path("data");
            switch (id) {
                case "9147857.1" -> remember("qaDept", data);
                case "9147857.2" -> assertEquals(expand("QA-{{qaNonce}}"), data.required("name").asText());
                case "9147857.4" -> assertEquals(expand("QA2-{{qaNonce}}"), data.required("name").asText());
                case "9147894.2" -> assertTrue(data.isArray() && !data.isEmpty());
                default -> assertFalse(response.has("data"), id);
            }
        });
        assertEquals(Set.of(1L), rows.keySet());
        complete(10, 8);
    }

    @Test
    void menuReadAfterCreateRenameAndDelete() {
        Map<Long, MenuDO> rows = new HashMap<>();
        var store = mock(MenuService.class);
        when(store.getById(anyLong())).thenAnswer(i -> read(rows, i.getArgument(0), MenuDO.class));
        when(store.list(org.mockito.ArgumentMatchers.<LambdaQueryWrapper<MenuDO>>any())).thenAnswer(i -> new ArrayList<>(rows.values()));
        when(store.save(any())).thenAnswer(i -> {
            MenuDO row = i.getArgument(0);
            row.setId(2L);
            assertEquals(0L, row.getParentId());
            return rows.putIfAbsent(row.getId(), row) == null;
        });
        when(store.updateById(any())).thenAnswer(i -> {
            MenuDO row = i.getArgument(0);
            return rows.replace(row.getId(), row) != null;
        });
        when(store.removeById(anyLong())).thenAnswer(i -> rows.remove(i.getArgument(0, Long.class)) != null);
        var manager = wired(new MenuManager());
        setField(manager, "menuService", store);
        setField(manager, "userManager", mock(UserManager.class));
        var controller = new MenuController();
        setField(controller, "menuManager", manager);
        setField(controller, "menuWebAssembler", new MenuWebAssembler());
        setField(controller, "visionAuth", auth);
        setField(controller, "tianyanActors", mock(TianyanActors.class));
        business("menu", advised(controller), (id, response) -> {
            var data = response.path("data");
            switch (id) {
                case "9147893.2", "9147893.3", "9147893.4" -> assertTrue(data.isArray(), id);
                case "9147893.5", "9147893.6" -> assertTrue(data.isBoolean() && !data.booleanValue(), id);
                case "9147893.7" -> remember("bizMenu", data);
                case "9147893.8" -> assertEquals(expand("QA{{bizStamp}}"), data.required("menuCode").asText());
                case "9147893.10" -> assertEquals(expand("Updated{{bizStamp}}"), data.required("menuCode").asText());
                default -> assertFalse(response.has("data"), id);
            }
        });
        assertTrue(rows.isEmpty());
        complete(14, 12);
    }

    @Test
    void roleRequiresSeparateWriteGrantsAndReadsCurrentState() {
        Map<Long, RoleDO> rows = new HashMap<>();
        var mapper = mock(RoleMapper.class);
        when(mapper.selectById(anyLong())).thenAnswer(i -> read(rows, i.getArgument(0), RoleDO.class));
        when(mapper.selectPage(any(), any())).thenAnswer(i -> page(rows));
        when(mapper.insert(any(RoleDO.class))).thenAnswer(i -> {
            RoleDO row = i.getArgument(0);
            row.setId(2L);
            return rows.putIfAbsent(row.getId(), row) == null ? 1 : 0;
        });
        when(mapper.updateById(any(RoleDO.class))).thenAnswer(i -> {
            RoleDO row = i.getArgument(0);
            return rows.replace(row.getId(), row) != null ? 1 : 0;
        });
        when(mapper.deleteById(anyLong())).thenAnswer(i -> rows.remove(i.getArgument(0, Long.class)) == null ? 0 : 1);
        var manager = wired(new RoleManager());
        setField(manager, "roleMapper", mapper);
        setField(manager, "menuMapper", mock(MenuMapper.class));
        var controller = new RoleController();
        setField(controller, "roleManager", manager);
        when(auth.hasActiveRolePermission(eq(1L), anyString())).thenReturn(true);
        business("role", advised(controller), (id, response) -> {
            switch (id) {
                case "9147895.3" -> {
                    assertEquals(expand("QA{{bizStamp}}"), response.at("/data/items/0/name").asText());
                    remember("bizRole", response.at("/data/items/0/id"));
                }
                case "9147895.4" -> assertEquals(expand("QA{{bizStamp}}"), response.at("/data/name").asText());
                case "9147895.6" -> assertEquals(expand("Updated{{bizStamp}}"), response.at("/data/name").asText());
                default -> assertEquals(2, response.size(), id);
            }
        });
        for (String operation : List.of("Create", "Edit", "Delete"))
            verify(auth).hasActiveRolePermission(1L, "System:Role:" + operation);
        assertTrue(rows.isEmpty());
        complete(10, 8);
    }

    @Test
    void userReadAfterWriteAndNameAvailability() {
        if (TableInfoHelper.getTableInfo(UserDO.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "mock"), UserDO.class);
        }
        var admin = new UserDO();
        admin.setId(1L);
        admin.setUsername("admin");
        admin.setStatus(1);
        Map<Long, UserDO> rows = new LinkedHashMap<>();
        rows.put(admin.getId(), admin);
        var users = mock(UserMapper.class);
        when(users.selectPage(any(), any())).thenAnswer(i -> page(rows));
        when(users.selectById(anyLong())).thenAnswer(i -> read(rows, i.getArgument(0), UserDO.class));
        when(users.selectCount(any())).thenAnswer(i -> {
            LambdaQueryWrapper<UserDO> query = i.getArgument(0);
            String filter = query.getSqlSegment();
            var params = query.getParamNameValuePairs().values();
            return rows.values().stream().filter(row -> !params.contains(row.getId()))
                .filter(row -> filter.contains("username") && params.contains(row.getUsername())
                    || filter.contains("email") && params.contains(row.getEmail())
                    || filter.contains("phone") && params.contains(row.getPhone())).count();
        });
        when(users.insert(any(UserDO.class))).thenAnswer(i -> {
            UserDO row = i.getArgument(0);
            row.setId(2L);
            assertNotNull(row.getPassword());
            return rows.putIfAbsent(row.getId(), row) == null ? 1 : 0;
        });
        when(users.updateById(any(UserDO.class))).thenAnswer(i -> {
            UserDO changes = i.getArgument(0);
            var existing = rows.get(changes.getId());
            if (existing == null) return 0;
            existing.setNickname(changes.getNickname());
            existing.setStatus(changes.getStatus());
            return 1;
        });
        when(users.deleteById(anyLong())).thenAnswer(i -> rows.remove(i.getArgument(0, Long.class)) == null ? 0 : 1);
        var roles = mock(RoleMapper.class);
        var links = mock(UserRoleMapper.class);
        var role = new RoleMapper.UserRoleRow();
        role.setUserId(1L);
        role.setId(1L);
        role.setRoleName("admin");
        role.setStatus(1);
        when(roles.selectRolesByUserIds(argThat(ids -> ids.contains(1L)))).thenReturn(List.of(role));
        when(links.selectLinksByUserIds(argThat(ids -> ids.contains(1L))))
            .thenReturn(List.of(new UserRoleDO(1L, null, 1L, 1L)));
        var manager = wired(new UserManager());
        setField(manager, "userMapper", users);
        setField(manager, "roleMapper", roles);
        setField(manager, "userRoleMapper", links);
        var controller = new UserController();
        setField(controller, "authService", auth);
        setField(controller, "userManager", manager);
        business("user", advised(controller), (id, response) -> {
            var data = response.path("data");
            assertFalse(data.toString().contains("\"password\""), id);
            switch (id) {
                case "9147892.2" -> assertEquals("admin", data.required("username").asText());
                case "9147892.3", "9147892.8", "9147892.12", "9147892.15" -> checkUserPage(id, data);
                case "9147892.4", "9147892.5", "9147892.6", "9147892.16" -> assertTrue(data.isBoolean() && !data.booleanValue(), id);
                case "9147892.7" -> remember("bizUser", data);
                case "9147892.9", "9147892.11", "9147892.14" -> assertTrue(data.isBoolean() && data.booleanValue(), id);
                case "9147892.10" -> assertEquals(expand("QA{{bizStamp}}"), data.required("username").asText());
                case "9147892.13" -> assertEquals(expand("Updated{{bizStamp}}"), data.required("nickname").asText());
                default -> fail("Unexpected step " + id);
            }
        });
        assertEquals(Set.of(1L), rows.keySet());
        complete(18, 12);
    }

    private void checkUserPage(String id, JsonNode data) {
        var items = data.required("items");
        boolean withUser = id.equals("9147892.8") || id.equals("9147892.12");
        assertEquals(withUser ? 2 : 1, items.size(), id);
        assertEquals(items.size(), data.required("total").asInt(), id);
        assertEquals("admin", items.at("/0/username").asText());
        assertEquals(1L, items.at("/0/id").longValue());
        assertEquals(1, items.at("/0/status").intValue());
        assertEquals(1L, items.at("/0/roleIds/0").longValue());
        assertEquals(1L, items.at("/0/roles/0/id").longValue());
        assertEquals(1, items.at("/0/roles/0/status").intValue());
        if (withUser) {
            assertEquals(expand("QA{{bizStamp}}"), items.at("/1/username").asText());
            assertEquals(Long.parseLong(vars.get("bizUser")), items.at("/1/id").longValue());
            assertEquals(1, items.at("/1/status").intValue());
            String nickname = id.endsWith(".8") ? "QA{{bizStamp}}" : "Updated{{bizStamp}}";
            assertEquals(expand(nickname), items.at("/1/nickname").asText());
        }
    }

    /** Explicit offline replay of the byte-pinned private Apifox export. */
    static class DeviceWorkflowIT {
        @Test
        void deviceReadAfterRenameAndDelete() throws Exception {
            new DeviceWorkflow().deviceReadAfterRenameAndDelete();
        }

        @Test
        void bulkMutationAndRegisteredAssetRefusal() throws Exception {
            new DeviceWorkflow().bulkMutationAndRegisteredAssetRefusal();
        }

        @Test
        void channelAliasesAndStaleNameDeletion() throws Exception {
            new DeviceWorkflow().channelAliasesAndStaleNameDeletion();
        }

        @Test
        void platformBindingDeduplicationAndRegistrationLifecycle() throws Exception {
            new CascadeWorkflow().platformBindingDeduplicationAndRegistrationLifecycle();
        }

        @Test
        void commandValidationAndProtocolRejections() throws Exception {
            new CommandWorkflow().commandValidationAndProtocolRejections();
        }

        @Test
        void missingAlarmAndInvalidSubscriptionDoNotWrite() throws Exception {
            new CommandWorkflow().missingAlarmAndInvalidSubscriptionDoNotWrite();
        }
    }
}
