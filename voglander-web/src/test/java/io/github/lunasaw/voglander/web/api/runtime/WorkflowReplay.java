package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.web.api.auth.AuthController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ResourcesConfig;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** Run a pinned Apifox workflow with the real MVC route, JWT boundary, aspect and exception handlers. */
abstract class WorkflowReplay {
    static final ObjectMapper JSON = new ObjectMapper();
    final Map<String, String> vars = new HashMap<>();
    final AuthService auth = mock(AuthService.class);
    final Set<String> calls = new HashSet<>();
    final JsonNode cases;
    final UserDTO admin = new UserDTO();
    private final Map<String, UserDTO> sessions = new HashMap<>();

    WorkflowReplay(String name, String digest) throws Exception {
        Path file = Path.of("scripts/backend-regression", name);
        byte[] bytes = Files.readAllBytes(Files.exists(file) ? file : Path.of("..").resolve(file));
        assertEquals(digest, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        cases = JSON.readTree(bytes).required("cases");
        vars.put("qaUsername", "admin");
        vars.put("qaPassword", UUID.randomUUID().toString());
        admin.setUsername("admin");
        admin.setId(1L);
        admin.setStatus(1);
        admin.setPermissions(List.of());
        when(auth.login(any())).thenAnswer(i -> {
            String token = UUID.randomUUID().toString();
            sessions.put(token, admin);
            return token;
        });
        when(auth.getUserByToken(anyString())).thenAnswer(i -> sessions.get(i.getArgument(0, String.class)));
        doAnswer(i -> {
            assertNotNull(sessions.remove(i.getArgument(0, String.class)));
            return null;
        }).when(auth).logout(anyString());
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ResourcesConfig.class, SameUrlDataInterceptor.class, JwtAuthInterceptor.class, GlobalExceptionHandler.class})
    static class Routes {}

    static Object advised(Object controller) {
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        return proxy.getProxy();
    }

    final void run(List<?> controllers, int... scenarios) {
        var login = new AuthController();
        setField(login, "authService", auth);
        new WebApplicationContextRunner().withUserConfiguration(Routes.class).withPropertyValues("token.header=Authorization")
            .withInitializer(ctx -> {
                var factory = ctx.getBeanFactory();
                factory.registerSingleton("auth", auth);
                factory.registerSingleton("redis", mock(RedisCache.class));
                factory.registerSingleton("login", advised(login));
                controllers.forEach(c -> factory.registerSingleton(c.getClass().getName(), c));
            }).run(ctx -> {
                var mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
                for (int scenario : scenarios) {
                    for (JsonNode step : cases.required(Integer.toString(scenario))) execute(mvc, scenario, step);
                    assertTrue(sessions.isEmpty(), "session left open: " + scenario);
                }
            });
    }

    final String expand(String template) {
        for (var value : vars.entrySet()) template = template.replace("{{" + value.getKey() + "}}", value.getValue());
        assertFalse(template.contains("{{"), "Unbound Apifox request variable");
        return template;
    }

    MockHttpServletRequestBuilder build(URI uri, HttpMethod method, JsonNode step) {
        return request(method, uri);
    }

    void before(int scenario, JsonNode step, MockHttpServletRequestBuilder request) throws Exception {}

    private void execute(MockMvc mvc, int scenario, JsonNode step) throws Exception {
        int number = step.get("step").intValue();
        String id = scenario + "." + number;
        String route = step.get("route").asText();
        String method = route.split(" ")[0];
        URI uri = URI.create(expand(step.get("path").asText()));
        var request = build(uri, HttpMethod.valueOf(method), step).servletPath(uri.getPath());
        if (step.has("auth")) request.header("Authorization", "Bearer " + expand("{{qaToken}}"));
        if (step.has("body")) request.contentType("application/json").content(expand(step.get("body").asText()));
        if (step.has("contentType")) request.contentType(step.get("contentType").asText());
        if (step.has("referrer")) request.header("Referer", expand(step.get("referrer").asText()));
        before(scenario, step, request);
        var result = mvc.perform(request).andReturn();
        assertInstanceOf(HandlerMethod.class, result.getHandler(), id);
        assertEquals(route, method + " " + result.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE), id);
        if (result.getRequest().isAsyncStarted()) result = mvc.perform(asyncDispatch(result)).andReturn();
        var response = result.getResponse();
        assertEquals(step.get("http").intValue(), response.getStatus(), id + " " + route);
        assertTrue(calls.add(id));
        if (step.has("noStore")) assertTrue(response.getHeader("Cache-Control").contains("no-store"), id);
        if (!step.has("code")) {
            binary(id, step, response);
            return;
        }
        assertTrue(response.getContentType().startsWith("application/json"), id);
        var body = JSON.readTree(response.getContentAsByteArray());
        assertEquals(step.required("code"), body.required("code"), id);
        if (step.has("msg")) assertEquals(step.get("msg"), body.required("msg"), id);
        if (step.has("noData")) assertFalse(body.has("data"), id);
        var data = body.path("data");
        if (step.get("code").asInt() != 0) {
            assertTrue(data.isMissingNode() || data.isNull(), id);
            assertFalse(body.required("msg").asText().isBlank(), id);
        }
        if (step.has("expected")) assertEquals(step.get("expected"), data, id);
        switch (route) {
            case "POST /auth/login" -> {
                String token = data.required("accessToken").asText();
                assertTrue(sessions.containsKey(token));
                vars.put("qaToken", token);
            }
            case "POST /auth/logout" -> {
                vars.remove("qaToken");
                assertTrue(sessions.isEmpty());
            }
            case "GET /auth/codes" -> assertEquals("请先登录", body.required("msg").asText());
            default -> check(scenario, step, body);
        }
    }

    abstract void check(int scenario, JsonNode step, JsonNode response) throws Exception;
    abstract void binary(String id, JsonNode step, MockHttpServletResponse response) throws Exception;
}
