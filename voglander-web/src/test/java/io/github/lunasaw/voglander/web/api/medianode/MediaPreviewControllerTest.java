package io.github.lunasaw.voglander.web.api.medianode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MediaPreviewControllerTest {
    private static final String PREFIX = "/api/v1/media-preview/";
    private static final String STREAM = "?node=trusted&vhost=__defaultVhost__&app=rtp&stream=gb_live_1";
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final AuthService auth = mock(AuthService.class);
    private final MockMvc mvc = productionLikeMvc();

    private MockMvc productionLikeMvc() {
        // A bare controller skips the production aspect which used to convert the exception to HTTP 200.
        var proxy = new AspectJProxyFactory(new MediaPreviewController(nodes, auth));
        proxy.setProxyTargetClass(true);
        proxy.addAspect(ControllerExceptionLogAspect.class);
        return MockMvcBuilders.standaloneSetup((MediaPreviewController) proxy.getProxy())
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private void authorized() {
        var user = new UserDTO();
        user.setPermissions(List.of("Media:List:Query"));
        when(auth.getUserByToken("valid")).thenReturn(user);
    }

    @Test void proxyIsRestrictedToAuthenticatedMediaViewersAndSafeIdentifiers() throws Exception {
        mvc.perform(get(PREFIX + "flv" + STREAM)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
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

    @Test void overloadedFlvReturns503AndReleasesItsSlotsForNewViewers() throws Exception {
        authorized();
        var connected = new CountDownLatch(16);
        var release = new CountDownLatch(1);
        var clientWorkers = Executors.newFixedThreadPool(16);
        var serverWorkers = Executors.newFixedThreadPool(16);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        upstream.setExecutor(serverWorkers);
        upstream.createContext("/rtp/gb_live_1.live.flv", exchange -> {
            try {
                exchange.getResponseHeaders().add("Content-Type", "video/x-flv");
                exchange.sendResponseHeaders(200, 0);
                try (var output = exchange.getResponseBody()) {
                    output.write("FLV".getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                    connected.countDown();
                    release.await(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        upstream.start();

        try {
            var node = new MediaNodeDTO();
            node.setEnabled(true);
            node.setHost("http://127.0.0.1:" + upstream.getAddress().getPort());
            when(nodes.getDTOByServerId("trusted")).thenReturn(node);
            var active = new ArrayList<Future<?>>();
            for (int i = 0; i < 16; i++) {
                active.add(clientWorkers.submit(() -> mvc.perform(get(PREFIX + "flv" + STREAM)
                    .header("Authorization", "Bearer valid")).andExpect(status().isOk())));
            }
            assertTrue(connected.await(8, TimeUnit.SECONDS), "all 16 admitted requests must reach the media server");
            mvc.perform(get(PREFIX + "flv" + STREAM).header("Authorization", "Bearer valid"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(503))
                .andExpect(header().string("Retry-After", "2"));
            release.countDown();
            for (var reader : active) reader.get(5, TimeUnit.SECONDS);
            mvc.perform(get(PREFIX + "flv" + STREAM).header("Authorization", "Bearer valid"))
                .andExpect(status().isOk()).andExpect(content().string("FLV"));
        } finally {
            release.countDown();
            upstream.stop(0);
            clientWorkers.shutdownNow();
            serverWorkers.shutdownNow();
        }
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
