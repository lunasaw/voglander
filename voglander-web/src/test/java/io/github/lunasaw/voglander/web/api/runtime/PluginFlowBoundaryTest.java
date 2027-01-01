package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

class PluginFlowBoundaryTest {
    @Test
    void flowOnlyAcceptsBearerAndNeverCachesAuthenticationErrors() throws Exception {
        String path = "/api/v1/vision/plugin-flows/catalog";
        var auth = mock(AuthService.class);
        var interceptor = new JwtAuthInterceptor(auth);
        var request = new MockHttpServletRequest("GET", path);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, path);
        request.setParameter("token", "synthetic-query");
        var response = new MockHttpServletResponse();
        var contract = SharedApifox.response("page:VisionPlugins:flowCatalog401", "GET", path);
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(contract.status(), response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals(JSON.parseObject(contract.body()), JSON.parseObject(response.getContentAsByteArray()));
        verifyNoInteractions(auth);
    }
}
