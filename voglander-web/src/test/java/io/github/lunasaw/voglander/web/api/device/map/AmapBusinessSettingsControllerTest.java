package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettingsTest.*;

class AmapBusinessSettingsControllerTest {
    @TempDir Path dir;
    static final String M = "/business-settings/amap", R = M + "/route";
    static final String UPDATE = "{\"webKey\":\"fixture_browser\"}";
    static final String ROUTE = "{\"webServiceKey\":\"" + "e".repeat(32) + "\"}";

    static MockMvc mvc(AmapBusinessSettings settings, boolean enabled) {
        var auth = mock(AuthService.class);
        for (String token : new String[]{"admin", "user", "disabled"}) {
            var user = new UserDTO();
            user.setId(token.equals("user") ? 2L : 1L);
            user.setStatus(token.equals("disabled") ? 0 : 1);
            when(auth.getUserByToken(token)).thenReturn(user);
        }
        return MockMvcBuilders.standaloneSetup(new AmapBusinessSettingsController(auth, settings, enabled)).build();
    }

    static void error(MockMvc mvc, MockHttpServletRequestBuilder request, int status, String code) throws Exception {
        mvc.perform(request.contentType("application/json"))
            .andExpect(status().is(status)).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.code").value(status)).andExpect(jsonPath("$.businessCode").value(code))
            .andExpect(jsonPath("$.msg").isNotEmpty()).andExpect(jsonPath("$.data").doesNotExist());
    }

    static MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer admin").contentType("application/json");
    }

    @Test void denyBeforeStorage() throws Exception {
        var storage = mock(AmapBusinessSettings.class);
        var mvc = mvc(storage, true);
        for (String token : new String[]{"", "Bearer disabled", "Bearer user"}) {
            for (var req : java.util.List.of(get(M), put(M).content(UPDATE), get(R), put(R).content(ROUTE), delete(R))) {
                error(mvc, req.header("Authorization", token), 403, "ADMIN_REQUIRED");
            }
        }
        verifyNoInteractions(storage);
    }

    @Test void degradedViewAndRecovery() throws Exception {
        settings(dir, "A").save(WEB, CODE);
        var storage = settings(dir, "B");
        var mvc = mvc(storage, true);
        mvc.perform(admin(get(M))).andExpect(status().isOk()).andExpect(jsonPath("$.data.webKey").value(WEB))
            .andExpect(jsonPath("$.data.ready").value(false)).andExpect(jsonPath("$.data.securityCodeConfigured").value(false))
            .andExpect(jsonPath("$.data.securityCodeUnreadable").value(true))
            .andExpect(jsonPath("$.data.businessCode").value("AMAP_SECURITY_CODE_UNREADABLE"));
        error(mvc, admin(put(M).content(UPDATE)), 409, "AMAP_SECURITY_CODE_UNREADABLE");
        mvc.perform(admin(put(M).content("{\"webKey\":\"" + WEB + "\",\"securityCode\":\"" + CODE + "\"}")))
            .andExpect(jsonPath("$.data.ready").value(true)).andExpect(jsonPath("$.data.securityCode").doesNotExist());
        mvc(storage, false).perform(admin(get(M))).andExpect(jsonPath("$.data.ready").value(false));
    }

    @Test void classifiedFailures() throws Exception {
        var mvc = mvc(settings(dir, ""), true);
        error(mvc, admin(put(M).content("{}")), 400, "AMAP_INPUT_INVALID");
        error(mvc, admin(put(R).content("{}")), 400, "AMAP_ROUTE_INPUT_INVALID");
        error(mvc, admin(put(R).content(ROUTE)), 409, "SERVER_SECRET_MISSING");
        settings(dir, "A").saveRouteServiceKey(CODE);
        error(mvc, admin(get(R)), 503, "SERVER_SECRET_MISSING");
        Files.writeString(dir.resolve("map"), "bad");
        error(mvc, admin(get(M)), 503, "AMAP_SETTINGS_UNREADABLE");
        error(mvc(settings(dir, "B"), true), admin(get(R)), 503, "AMAP_ROUTE_SETTINGS_UNREADABLE");
    }
}
