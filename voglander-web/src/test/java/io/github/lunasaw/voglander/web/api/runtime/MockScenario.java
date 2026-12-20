package io.github.lunasaw.voglander.web.api.runtime;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.StreamSupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ExternalApiReplay;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.HandlerMapping;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** Replays the authenticated business segment. The independent session test covers login and logout. */
final class MockScenario {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Map<String, String> variables = new HashMap<>();
    private final List<Map<String, Object>> observed = new ArrayList<>();
    private final Set<String> routes = new HashSet<>();
    private final MockMvc mvc;
    private final JsonNode steps;
    private final int scenario;
    private int next = 2;

    MockScenario(int id, Object... controllers) throws Exception {
        scenario = id;
        var bytes = Files.readAllBytes(Path.of(System.getenv("VOG_APIFOX_CONTRACT")));
        assertEquals("6dd606ff555837ffb26a1ff3d434a660cdc782e9073bd8035bc9e6038968d71f",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        steps = StreamSupport.stream(JSON.readTree(bytes).required("scenarioIndex").spliterator(), false)
            .filter(s -> s.required("id").asInt() == id).findFirst().orElseThrow().required("steps");
        bind("qaStamp", "1700000000287");
        assertEquals("/auth/login", input(1).required("path").asText());
        assertEquals("/auth/logout", input(steps.size() - 1).required("path").asText());
        assertEquals("/auth/codes", input(steps.size()).required("path").asText());
        var proxies = Arrays.stream(controllers).map(c -> {
            var factory = new AspectJProxyFactory(c);
            factory.setProxyTargetClass(true);
            factory.addAspect(new ControllerExceptionLogAspect());
            return (Object) factory.getProxy();
        }).toArray();
        mvc = MockMvcBuilders.standaloneSetup(proxies).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new JwtAuthInterceptor(StateContract.auth())).build();
    }

    void bind(String key, Object value) {
        variables.put(key, value.toString());
    }

    private String expand(String template) {
        for (var e : variables.entrySet()) template = template.replace("{{" + e.getKey() + "}}", e.getValue());
        assertFalse(template.contains("{{"), "unbound variable");
        return template;
    }

    private JsonNode input(int index) {
        var step = steps.required(index - 1);
        assertEquals(index, step.required("number").asInt());
        assertFalse(step.required("disable").asBoolean());
        return step.required("customHttpRequest");
    }

    JsonNode call(int index) throws Exception {
        assertEquals(next++, index);
        var q = input(index);
        var path = expand(q.required("path").asText());
        var method = HttpMethod.valueOf(q.required("method").asText().toUpperCase(Locale.ROOT));
        var request = request(method, path).header("Authorization", "Bearer qaToken");
        if (q.at("/requestBody/data").isTextual()) {
            request.contentType("application/json").content(expand(q.at("/requestBody/data").asText()));
        }
        var result = mvc.perform(request).andReturn();
        var response = result.getResponse();
        var pattern = result.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        assertNotNull(pattern, scenario + "/" + index);
        routes.add(method + " " + pattern);
        var body = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var script = q.required("postProcessors").required(0).required("data").asText();
        observed.add(Map.of("id", scenario + "/" + index, "method", method.name(), "url", "http://localhost" + path,
            "code", response.getStatus(), "body", body, "script", script, "variables", Map.copyOf(variables)));
        var json = JSON.readTree(body);
        assertTrue(script.contains("status(" + response.getStatus() + ")"), "HTTP step " + index);
        assertTrue(script.contains("业务码 " + json.path("code").asText() + "\""),
            () -> "Step " + index + " received " + json.path("code") + " " + json.path("msg"));
        return json.path("data");
    }

    void verify(int expectedRoutes, int assertions) throws Exception {
        assertEquals(steps.size() - 1, next);
        assertEquals(expectedRoutes, routes.size());
        ExternalApiReplay.verifyAssertions(observed, expectedRoutes, steps.size() - 3, assertions);
    }
}
