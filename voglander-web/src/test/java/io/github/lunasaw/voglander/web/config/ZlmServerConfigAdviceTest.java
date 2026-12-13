package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import io.github.lunasaw.zlm.api.controller.ZlmApiController;
import io.github.lunasaw.zlm.entity.ServerNodeConfig;
import io.github.lunasaw.zlm.entity.ServerResponse;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;

class ZlmServerConfigAdviceTest {
    private final ZlmServerConfigAdvice advice = new ZlmServerConfigAdvice();

    @Test
    void projectsOnlyProvidedSettingsWithoutMutatingTheSdk() {
        var first = new ServerNodeConfig();
        first.setHttpPort("0");
        var second = new ServerNodeConfig();
        second.setGeneralMediaServerId("");
        var source = ServerResponse.success(List.of(first, second));
        source.setMsg("ok");
        source.setResult("result");
        var projected = assertInstanceOf(ServerResponse.class, apply(source));
        assertEquals(source.getCode(), projected.getCode());
        assertEquals(source.getMsg(), projected.getMsg());
        assertEquals(source.getResult(), projected.getResult());
        var rows = assertInstanceOf(List.class, projected.getData());
        assertEquals(2, rows.size());
        assertEquals(Map.of("http.port", first.getHttpPort()), rows.get(0));
        assertEquals(Map.of("general.mediaServerId", second.getGeneralMediaServerId()), rows.get(1));
        assertSame(first, source.getData().get(0));
        assertSame(second, source.getData().get(1));
    }

    @Test
    void onlySelectsServerConfigAndPreservesEmptyBodies() throws Exception {
        var config = ZlmApiController.class.getMethod("getServerConfig");
        assertTrue(advice.supports(new MethodParameter(config, -1), null));
        for (var method : ZlmApiController.class.getDeclaredMethods()) {
            if (!config.equals(method)) assertFalse(advice.supports(new MethodParameter(method, -1), null));
        }
        assertNull(apply(null));
        var missing = new ServerResponse<>();
        missing.setCode(-1);
        assertSame(missing, apply(missing));
        var error = ServerResponse.success(List.of(new ServerNodeConfig()));
        error.setCode(-1);
        assertSame(error, apply(error));
        var empty = ServerResponse.success(List.of());
        assertSame(empty, apply(empty));
    }

    private Object apply(Object value) {
        return advice.beforeBodyWrite(value, null, null, null, null, null);
    }
}
