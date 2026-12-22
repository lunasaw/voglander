package io.github.lunasaw.voglander.web.api.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ProtocolLabRuntimeSettings;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** #475. Requests come from the frozen Apifox selection. State checks live next to the real MVC calls. */
final class StateContract {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JsonNode cases;
    private final Map<String, String> variables = new HashMap<>();
    private final List<String> calls = new ArrayList<>();
    private final MockMvc mvc;

    static AuthService auth() {
        var auth = mock(AuthService.class);
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        admin.setPermissions(List.of("Device:Cmd:Live", "Media:StreamProxy:Edit", "Media:StreamProxy:Play"));
        var member = new UserDTO();
        member.setId(2L);
        member.setStatus(1);
        when(auth.getUserByToken("qaToken")).thenReturn(admin);
        when(auth.getUserByToken("qaMemberToken")).thenReturn(member);
        return auth;
    }

    static StateContract business(Object controller) throws IOException {
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        return new StateContract(proxy.getProxy(), new JwtAuthInterceptor(auth()));
    }

    static StateContract lab(Object controller, ProtocolLabRuntimeSettings settings, AuthService auth) throws IOException {
        // The lab guard is registered before the generic API guard, including for anonymous requests.
        class Guards extends InterceptorRegistry {
            HandlerInterceptor guard() {
                settings.addInterceptors(this);
                return (HandlerInterceptor) getInterceptors().get(0);
            }
        }
        return new StateContract(controller, new Guards().guard(), new JwtAuthInterceptor(auth));
    }

    StateContract(Object controller, HandlerInterceptor... guards) throws IOException {
        Path file = Path.of("scripts/backend-regression/steps-475.json");
        if (!Files.exists(file)) file = Path.of("..").resolve(file);
        cases = JSON.readTree(Files.readAllBytes(file));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(guards).build();
    }

    MockMvc mvc() {
        return mvc;
    }

    void bind(String variable, String value) {
        variables.put("{{" + variable + "}}", value);
    }

    private String expand(String raw) {
        for (var entry : variables.entrySet()) raw = raw.replace(entry.getKey(), entry.getValue());
        assertFalse(raw.contains("{{"), "unbound variable");
        return raw;
    }

    JsonNode step(String key) {
        return cases.required(key);
    }

    JsonNode requestData(String key) throws IOException {
        return JSON.readTree(expand(step(key).required("body").textValue()));
    }

    private MvcResult send(String key) throws Exception {
        JsonNode input = step(key);
        var method = HttpMethod.valueOf(input.required("method").textValue().toUpperCase(Locale.ROOT));
        String path = expand(input.required("path").textValue());
        var request = request(method, path).with(r -> {
            r.setServletPath(path);
            return r;
        });
        if (input.has("token")) request.header("Authorization", "Bearer " + input.get("token").textValue());
        input.path("query").fields().forEachRemaining(e -> request.param(e.getKey(), e.getValue().textValue()));
        if (input.has("body")) request.contentType(MediaType.APPLICATION_JSON).content(expand(input.get("body").textValue()));
        MvcResult result = mvc.perform(request).andReturn();
        calls.add(key);
        return result;
    }

    JsonNode call(String key) throws Exception {
        var input = step(key);
        var response = send(key).getResponse();
        assertEquals(input.required("http").intValue(), response.getStatus(), key);
        assertTrue(response.getContentType().startsWith("application/json"), key);
        var body = JSON.readTree(response.getContentAsByteArray());
        assertEquals(input.required("code"), body.required("code"), () -> key + " " + body);
        if (response.getStatus() >= 400) assertTrue(body.path("data").isMissingNode() || body.path("data").isNull());
        if (key.startsWith("managed-") && response.getStatus() == 403) {
            assertEquals("Protocol lab unavailable", body.required("msg").textValue());
        }
        return body;
    }

    void flv(String key, byte[] expected) throws Exception {
        var result = send(key);
        assertTrue(result.getRequest().isAsyncStarted());
        result.getAsyncResult(5000);
        var response = mvc.perform(asyncDispatch(result)).andReturn().getResponse();
        assertEquals(step(key).required("http").intValue(), response.getStatus());
        assertTrue(response.getContentType().startsWith("video/x-flv"));
        assertTrue(response.getHeader("Cache-Control").contains("no-store"));
        assertArrayEquals(expected, response.getContentAsByteArray());
    }

    void order(String group, Integer... numbers) {
        assertEquals(java.util.Arrays.stream(numbers).map(n -> group + "-" + n).toList(), calls);
    }
}
