package io.github.lunasaw.voglander.web.api.tianyan;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.tianyan.TianyanActors;
import io.github.lunasaw.voglander.service.tianyan.TianyanApplication;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.device.map.AmapProxyController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TianyanMapConfigTest {
    private static final String PUBLIC_KEY = "fixture_web_key";
    private static final String SERVER_CODE = "0".repeat(32);

    @Test
    void bothAliasesExposeOnlyThePublicWebKeyToAnEnrolledNonAdmin() throws Exception {
        MockMvc mvc = mvc(new AmapProxyController(PUBLIC_KEY, SERVER_CODE), true);
        for (String base : new String[]{"/api/tianyan/v1", "/tianyan/v1"}) {
            mvc.perform(get(base + "/map-config").header("Authorization", "Bearer enrolled"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data.webKey").value(PUBLIC_KEY));
            mvc.perform(get(base + "/map-config").header("Authorization", "Bearer admin"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(PUBLIC_KEY))));
            mvc.perform(get(base + "/map-config")).andExpect(status().isUnauthorized());
            mvc.perform(get(base + "/map-config").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void disabledAndUnconfiguredMapsNeverReturnAnyKey() throws Exception {
        mvc(null, true).perform(get("/api/tianyan/v1/map-config").header("Authorization", "Bearer enrolled"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.reason").value("MAP_DISABLED"))
            .andExpect(jsonPath("$.data.webKey").doesNotExist());
        mvc(new AmapProxyController(PUBLIC_KEY, ""), true)
            .perform(get("/api/tianyan/v1/map-config").header("Authorization", "Bearer enrolled"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.reason").value("MAP_NOT_CONFIGURED"))
            .andExpect(jsonPath("$.data.webKey").doesNotExist());
        mvc(new AmapProxyController(PUBLIC_KEY, SERVER_CODE), false)
            .perform(get("/api/tianyan/v1/map-config").header("Authorization", "Bearer enrolled"))
            .andExpect(status().isNotFound());
    }

    private MockMvc mvc(AmapProxyController proxy, boolean enabled) {
        var beans = new StaticListableBeanFactory();
        if (proxy != null) beans.addBean("proxy", proxy);
        var auth = mock(AuthService.class);
        var enrolled = new UserDTO();
        enrolled.setId(2L);
        var admin = new UserDTO();
        admin.setId(1L);
        when(auth.getUserByToken("enrolled")).thenReturn(enrolled);
        when(auth.getUserByToken("admin")).thenReturn(admin);
        var app = new TianyanApplication(null, null, new TianyanActors(enabled, false, false, "2"), false);
        return MockMvcBuilders.standaloneSetup(new TianyanController(new AuthenticatedUserResolver(auth), app,
            null, null, beans.getBeanProvider(AmapProxyController.class))).build();
    }
}
