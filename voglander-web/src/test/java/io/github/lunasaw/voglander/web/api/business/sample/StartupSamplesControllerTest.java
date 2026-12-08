package io.github.lunasaw.voglander.web.api.business.sample;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StartupSamplesControllerTest {
    private static final String PATH = "/business-settings/startup-samples";

    @Test
    void absentAndNonAdminSessionsAreRejected() throws Exception {
        var auth = auth(Map.of("operator", user(4L, 1), "disabled", user(1L, 0)));
        var mvc = MockMvcBuilders.standaloneSetup(new StartupSamplesController(auth)).build();
        mvc.perform(get(PATH)).andExpect(status().isForbidden());
        mvc.perform(get(PATH).header("Authorization", "Bearer operator")).andExpect(status().isForbidden());
        mvc.perform(get(PATH).header("Authorization", "Bearer disabled")).andExpect(status().isForbidden());
    }

    @Test
    void returnsStableSeparatedSampleRowsAndDoesNotAllowWrites() throws Exception {
        var auth = auth(Map.of("admin", user(1L, 1)));
        var controller = new StartupSamplesController(auth);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get(PATH).header("Authorization", "Bearer admin"))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.source").value("STARTUP_SAMPLE"))
            .andExpect(jsonPath("$.data.schemaVersion").value(1))
            .andExpect(jsonPath("$.data.items.length()").value(8));
        mvc.perform(post(PATH).header("Authorization", "Bearer admin")).andExpect(status().isMethodNotAllowed());
        var rows = controller.get("Bearer admin").getBody().getData().items();
        var ids = new HashSet<String>();
        var categories = new HashSet<String>();
        rows.forEach(row -> {
            assertTrue(row.id().startsWith("sample-"));
            assertTrue(ids.add(row.id()));
            categories.add(row.category());
        });
        assertEquals(Set.of("MEDIA", "RECORDING", "TIANYAN", "IMAGE_COLLECTION"), categories);
        assertEquals(rows, controller.get("Bearer admin").getBody().getData().items());
    }

    private static AuthService auth(Map<String, UserDTO> accounts) {
        return (AuthService) Proxy.newProxyInstance(AuthService.class.getClassLoader(),
            new Class<?>[]{AuthService.class}, (proxy, method, arguments) -> {
                if ("getUserByToken".equals(method.getName())) return accounts.get(arguments[0]);
                throw new UnsupportedOperationException(method.getName());
            });
    }

    private static UserDTO user(long id, int status) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(status);
        return user;
    }
}
