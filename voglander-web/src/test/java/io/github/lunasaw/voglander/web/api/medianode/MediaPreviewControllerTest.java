package io.github.lunasaw.voglander.web.api.medianode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MediaPreviewControllerTest {
    private static final String PREFIX = "/api/v1/media-preview/";
    private static final String STREAM = "?node=trusted&vhost=__defaultVhost__&app=rtp&stream=gb_live_1";
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final AuthService auth = mock(AuthService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new MediaPreviewController(nodes, auth)).build();

    private void authorized() {
        var user = new UserDTO();
        user.setPermissions(List.of("Media:List:Query"));
        when(auth.getUserByToken("valid")).thenReturn(user);
    }

    @Test void proxyIsRestrictedToAuthenticatedMediaViewersAndSafeIdentifiers() throws Exception {
        mvc.perform(get(PREFIX + "flv" + STREAM)).andExpect(status().isUnauthorized());
        var noMediaPermission = new UserDTO();
        noMediaPermission.setPermissions(List.of("Device:List"));
        when(auth.getUserByToken("other")).thenReturn(noMediaPermission);
        mvc.perform(get(PREFIX + "flv" + STREAM).header("Authorization", "Bearer other"))
            .andExpect(status().isForbidden());
        authorized();
        mvc.perform(get(PREFIX + "flv" + STREAM.replace("app=rtp", "app=onvif-cloud"))
            .header("Authorization", "Bearer valid")).andExpect(status().isNotFound());
        mvc.perform(get(PREFIX + "flv" + STREAM.replace("app=rtp", "app=onvif-cloud-lab"))
            .header("Authorization", "Bearer valid")).andExpect(status().isNotFound());
        mvc.perform(get(PREFIX + "flv" + STREAM.replace("stream=gb_live_1", "stream=../etc"))
            .header("Authorization", "Bearer valid")).andExpect(status().isBadRequest());
        verifyNoInteractions(nodes);
    }

    @Test void bridgeDoesNotForwardBrowserCredentialsAndUsesFixedZlmEndpoints() throws Exception {
        authorized();
        var sdp = new AtomicReference<String>();
        var authHeader = new AtomicReference<String>();
        var flvTarget = new AtomicReference<String>();
        var streamServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            streamServer.createContext("/rtp/gb_live_1.live.flv", e -> {
                flvTarget.set(e.getRequestURI().toString());
                authHeader.set(e.getRequestHeaders().getFirst("Authorization"));
                var payload = "FLV-video".getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type", "video/x-flv");
                e.sendResponseHeaders(200, payload.length);
                try (var output = e.getResponseBody()) { output.write(payload); }
            });
            streamServer.createContext("/index/api/whep", e -> {
                sdp.set(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                var payload = "v=0\r\na=sendonly\r\n".getBytes(StandardCharsets.UTF_8);
                e.sendResponseHeaders(201, payload.length);
                try (var output = e.getResponseBody()) { output.write(payload); }
            });
            streamServer.start();
            var trusted = new MediaNodeDTO();
            trusted.setEnabled(true);
            trusted.setHost("http://127.0.0.1:" + streamServer.getAddress().getPort());
            when(nodes.getDTOByServerId("trusted")).thenReturn(trusted);
            mvc.perform(get(PREFIX + "flv" + STREAM).header("Authorization", "Bearer valid"))
                .andExpect(status().isOk()).andExpect(content().string("FLV-video"));
            mvc.perform(post(PREFIX + "webrtc" + STREAM).contentType("application/json")
                .content("{\"sdp\":\"v=0\\r\\na=recvonly\\r\\n\"}").header("Authorization", "Bearer valid"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("v=0\r\na=sendonly\r\n"));
            assertEquals("/rtp/gb_live_1.live.flv?vhost=__defaultVhost__", flvTarget.get());
            assertEquals(null, authHeader.get());
            assertEquals("v=0\r\na=recvonly\r\n", sdp.get());
        } finally {
            streamServer.stop(0);
        }
    }
}
