package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService;
import io.github.lunasaw.voglander.service.event.OnvifCollectionFixture;
import io.github.lunasaw.voglander.web.api.event.assembler.DeviceEventWebAssembler;
import io.github.lunasaw.voglander.web.api.event.controller.DeviceEventController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

/** A real JWT, scoped registration and the production query controllers over the same temporary database. */
abstract class OnvifReadFixture extends OnvifCollectionFixture {
    private static final String PERMISSION = DeviceEventQueryService.REQUIRED_PERMISSION;
    protected static final String SESSION = "onvif-reader";
    private String bearer;
    protected EventResourceAclManager acl;
    private MockMvc http;

    protected void web() {
        var user = new UserDTO();
        user.setId(107L);
        user.setUsername("reader");
        user.setStatus(1);
        user.setRoles(List.of());
        user.setPermissions(List.of(PERMISSION));
        String sid = SESSION;
        String token = JwtUtils.generateAccessToken(user.getId(), user.getUsername(), sid, Instant.now());
        bearer = "Bearer " + token;
        var sessions = mock(UserService.class);
        var roles = mock(UserManager.class);
        var auth = mock(AuthService.class);
        when(auth.getUserByToken(token)).thenReturn(user);
        when(auth.hasActiveRolePermission(107L, PERMISSION)).thenReturn(true);
        when(sessions.getUserBySession(107L, sid)).thenReturn(user);
        when(roles.hasActiveRolePermission(107L, PERMISSION)).thenReturn(true);
        acl = new EventResourceAclManager(new EventResourceAclStore(db), sessions, roles, Clock.systemUTC());
        var controller = new DeviceEventController(new DeviceEventQueryService(registry, acl, writer),
            new DeviceEventWebAssembler());
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        Object advised = proxy.getProxy();
        http = standaloneSetup(advised).addInterceptors(new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    protected JSONObject read(String id, int status) throws Exception {
        var path = "/api/v1/events/" + (id == null ? "page" : id);
        var request = id == null ? post(path).contentType("application/json").content(JSON.toJSONBytes(Map.of())) : get(path);
        var result = http.perform(request.servletPath(path).header("Authorization", bearer)).andReturn().getResponse();
        assertEquals(status, result.getStatus());
        var body = JSON.parseObject(result.getContentAsByteArray());
        if (status != 200) {
            assertNull(body.get("data"));
            return null;
        }
        return body.getJSONObject("data");
    }

    protected void assertSameRevision(String id, String revision, String status, Long duration) throws Exception {
        var page = read(null, 200);
        assertEquals(1L, page.getLong("total"));
        var detail = read(id, 200);
        for (var view : List.of(page.getJSONArray("items").getJSONObject(0), detail)) {
            assertEquals(id, view.getString("eventId"));
            assertEquals(revision, view.get("revision"));
            assertEquals(status, view.get("status"));
            assertEquals("ONVIF", view.get("protocol"));
            assertTrue(view.containsKey("durationMs"));
            assertEquals(duration, view.getLong("durationMs"));
        }
    }
}
