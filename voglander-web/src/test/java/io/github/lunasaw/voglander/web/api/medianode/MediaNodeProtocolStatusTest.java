package io.github.lunasaw.voglander.web.api.medianode;

import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaNodeProtocolStatusTest {
    @Test
    void queriesOnlyAdvertisedReadOnlyApisAndReturnsNoPeerDetails() throws Exception {
        var requests = new AtomicInteger();
        var nodeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nodeServer.createContext("/index/api/", exchange -> {
            requests.incrementAndGet();
            String response = switch (exchange.getRequestURI().getPath()) {
                case "/index/api/getApiList" -> """
                    {"code":0,"data":["/index/api/listRtpServer","/index/api/listWebrtcRooms",
                    "/index/api/listWebrtcRoomKeepers","/index/api/listRtpSender","/index/api/searchOnvifDevice"]}
                    """;
                case "/index/api/listRtpServer" -> """
                    {"code":0}
                    """;
                case "/index/api/listWebrtcRooms" -> """
                    {"code":0,"data":[{"room_id":"private-room","ip":"10.0.0.1"}]}
                    """;
                case "/index/api/listWebrtcRoomKeepers" -> """
                    {"code":-1,"msg":"private-error"}
                    """;
                default -> """
                    {"code":-1}
                    """;
            };
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) {
                body.write(bytes);
            }
        });
        nodeServer.start();
        try {
            var manager = mock(MediaNodeManager.class);
            var node = new MediaNodeDTO();
            node.setEnabled(true);
            node.setHost("http://127.0.0.1:" + nodeServer.getAddress().getPort());
            node.setSecret("temporary-test-secret");
            when(manager.getDTOByServerId("node")).thenReturn(node);
            var controller = new MediaNodeCapabilitiesController(manager);
            var result = controller.getProtocols("node");
            assertEquals(0, result.get("code"));
            var status = (MediaNodeCapabilitiesController.ProtocolStatus) result.get("data");
            assertEquals(new MediaNodeCapabilitiesController.ProtocolCount("available", 0), status.rtpReceivers());
            assertEquals(new MediaNodeCapabilitiesController.ProtocolCount("available", 1), status.webrtcRooms());
            assertEquals(new MediaNodeCapabilitiesController.ProtocolCount("unavailable", null), status.webrtcRoomKeepers());
            assertTrue(status.rtpSenderQuery());
            assertTrue(status.onvifDiscovery());
            assertFalse(status.onvifStreamUri());
            assertEquals(4, requests.get());
            assertFalse(result.toString().contains("private"));
            assertFalse(result.toString().contains("temporary-test-secret"));
            assertEquals(404, controller.getProtocols("missing").get("code"));
        } finally {
            nodeServer.stop(0);
        }
    }
}
