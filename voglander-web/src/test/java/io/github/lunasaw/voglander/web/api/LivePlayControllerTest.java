package io.github.lunasaw.voglander.web.api;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.web.api.live.assembler.LiveWebAssembler;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

@ExtendWith(MockitoExtension.class)
class LivePlayControllerTest {

    @InjectMocks LivePlayController controller;
    @Mock MediaPlayService          mediaPlayService;
    @Mock LiveWebAssembler          liveWebAssembler;

    MockMvc mvc;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void webRtcRoutesOfferOnlyForRequestedSession() throws Exception {
        when(mediaPlayService.negotiateWebRtc("gb_live_1", "v=0\r\n")).thenReturn("answer");
        mvc.perform(post("/api/v1/live/gb_live_1/webrtc")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"sdp\":\"v=0\\r\\n\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data").value("answer"));
    }

    @Test
    void sharedStartRequiresLivePermissionBeforeOpeningSession() throws Exception {
        String route = "/api/v1/live/start";
        var expected = SharedApifox.response("page:DeviceChannelList:preview", "POST", route);
        var viewer = new UserDTO();
        viewer.setId(7L);
        viewer.setPermissions(List.of());
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("viewer")).thenReturn(viewer);
        MockMvcBuilders.standaloneSetup(controller).addInterceptors(new JwtAuthInterceptor(auth)).build()
            .perform(post(route).servletPath(route).header("Authorization", "Bearer viewer")
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"deviceId":"dev1","channelId":"ch1"}
                    """))
            .andExpect(status().isForbidden()).andExpect(status().is(expected.status()))
            .andExpect(content().json(expected.body(), JsonCompareMode.STRICT));
        verifyNoInteractions(liveWebAssembler, mediaPlayService);
    }

    @Test
    void start_validReq_returns200() throws Exception {
        when(mediaPlayService.startLive(any())).thenReturn(new LivePlayDTO());
        when(liveWebAssembler.startReqToDto(any())).thenCallRealMethod();
        when(liveWebAssembler.dtoToVo(any())).thenCallRealMethod();

        mvc.perform(post("/api/v1/live/start")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"deviceId\":\"dev1\",\"channelId\":\"ch1\"}"))
            .andExpect(status().isOk());
    }

    @Test
    void start_missingDeviceId_returns400() throws Exception {
        mvc.perform(post("/api/v1/live/start")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"channelId\":\"ch1\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void stop_validReq_returns200() throws Exception {
        when(mediaPlayService.stopLive(any())).thenReturn(true);
        mvc.perform(post("/api/v1/live/stop")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"streamId\":\"gb_live_dev1_ch1\"}"))
            .andExpect(status().isOk());
    }

    @Test
    void get_validStreamId_returns200() throws Exception {
        when(mediaPlayService.getLive("s1")).thenReturn(new LivePlayDTO());
        when(liveWebAssembler.dtoToVo(any())).thenCallRealMethod();
        mvc.perform(get("/api/v1/live/s1")).andExpect(status().isOk());
    }
}
