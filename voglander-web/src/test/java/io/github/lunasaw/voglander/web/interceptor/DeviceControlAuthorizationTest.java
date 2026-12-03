package io.github.lunasaw.voglander.web.interceptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;

class DeviceControlAuthorizationTest {
    @ParameterizedTest
    @CsvSource({"/api/v1/ptz/preset,Device:Cmd:Ptz", "/api/v1/device-cmd/guard,Device:Cmd:Alarm"})
    void requiresOperationPermission(String path, String permission) throws Exception {
        AuthService auth = mock(AuthService.class);
        UserDTO actor = new UserDTO();
        actor.setPermissions(List.of("Device:Cmd:Query"));
        when(auth.getUserByToken("fixture-token")).thenReturn(actor);
        JwtAuthInterceptor interceptor = new JwtAuthInterceptor(auth);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setServletPath(path);
        request.addHeader("Authorization", "Bearer fixture-token");
        MockHttpServletResponse denied = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, denied, null));
        assertEquals(403, denied.getStatus());

        actor.setPermissions(List.of(permission));
        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), null));
    }
}
