package io.github.lunasaw.voglander.web.interceptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;

class VisionPipelineBearerTest {
    private final AuthService auth = mock(AuthService.class);
    private final JwtAuthInterceptor interceptor = new JwtAuthInterceptor(auth);

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/vision/pipeline-templates", "/api/v1/vision/pipeline-tasks",
        "/api/v1/vision/pipeline-tasks/task/events/event/original"})
    void pipelineOnlyAcceptsBearerAndNeverCachesResponses(String path) throws Exception {
        var request = request(path);
        when(auth.getUserByToken("query")).thenReturn(user());
        var denied = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, denied, null));
        assertEquals(401, denied.getStatus());
        assertEquals("no-store", denied.getHeader("Cache-Control"));
        verify(auth, never()).getUserByToken(anyString());

        var accepted = new MockHttpServletResponse();
        request.addHeader("Authorization", "Bearer valid");
        when(auth.getUserByToken("valid")).thenReturn(user());
        assertTrue(interceptor.preHandle(request, accepted, null));
        assertEquals("no-store", accepted.getHeader("Cache-Control"));
    }

    @Test
    void matrixParametersCannotWeakenTheMatchedRoutePolicy() throws Exception {
        var request = request("/api/v1/vision/pipeline-tasks;v=1/t/events");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/vision/pipeline-tasks/{taskId}/events");
        when(auth.getUserByToken("query")).thenReturn(user());
        var denied = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, denied, null));
        assertEquals(401, denied.getStatus());
        assertEquals("no-store", denied.getHeader("Cache-Control"));
        verifyNoInteractions(auth);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/vision/plugins/tasks", "/api/v1/vision/pipeline-tasks-archive"})
    void otherVisionEndpointsKeepTheirExistingAuthentication(String path) throws Exception {
        when(auth.getUserByToken("query")).thenReturn(user());
        var response = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(request(path), response, null));
        assertNull(response.getHeader("Cache-Control"));
    }

    private MockHttpServletRequest request(String path) {
        var request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        request.setParameter("token", "query");
        return request;
    }

    private UserDTO user() {
        var actor = new UserDTO();
        actor.setId(42L);
        actor.setStatus(1);
        return actor;
    }
}
