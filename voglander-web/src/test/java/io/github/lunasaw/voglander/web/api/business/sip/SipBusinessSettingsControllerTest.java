package io.github.lunasaw.voglander.web.api.business.sip;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Path;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SipBusinessSettingsControllerTest {
    @TempDir Path dir;
    private static final String URL = "/business-settings/gb28181-sip";
    private static final String PASSWORD = "isolated unit secret";
    @Test void samePageGateControlsMetadataSaveAndDeliberateReveal() throws Exception {
        var auth = mock(AuthService.class);
        var admin = new UserDTO(); admin.setId(1L); admin.setStatus(1);
        var member = new UserDTO(); member.setId(2L); member.setStatus(1);
        when(auth.getUserByToken("allowed")).thenReturn(admin);
        when(auth.getUserByToken("denied")).thenReturn(member);
        var settings = new SipBusinessSettings(dir.resolve("settings").toString(), "fixture-only-long-encryption-secret",
            "127.0.0.1", 5060, "34020000002000000001", "34020000001320000321", PASSWORD);
        var mvc = MockMvcBuilders.standaloneSetup(new SipBusinessSettingsController(auth, settings)).build();
        mvc.perform(get(URL)).andExpect(status().isForbidden()).andExpect(content().string(not(containsString(PASSWORD))));
        mvc.perform(get(URL+"/password").header("Authorization","Bearer denied"))
            .andExpect(status().isForbidden()).andExpect(content().string(not(containsString(PASSWORD))));
        var update = """
            {"serverHost":"127.0.0.1","serverPort":5062,"serverId":"34020000002000000001","deviceId":"34020000001320000321","expectedRevision":"0"}
            """;
        mvc.perform(put(URL).header("Authorization","Bearer denied").contentType("application/json").content(update))
            .andExpect(status().isForbidden());
        mvc.perform(get(URL).header("Authorization","Bearer allowed"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.data.revision").value("0")).andExpect(content().string(not(containsString(PASSWORD))));
        mvc.perform(get(URL+"/password").header("Authorization","Bearer allowed"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.data.password").value(PASSWORD));
        mvc.perform(put(URL).header("Authorization","Bearer allowed").contentType("application/json").content(update))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("pending"))
            .andExpect(content().string(not(containsString(PASSWORD))));
    }
}
