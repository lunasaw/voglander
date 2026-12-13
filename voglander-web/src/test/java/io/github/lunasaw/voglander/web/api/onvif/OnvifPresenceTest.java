package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class OnvifPresenceTest {
    private static final String INFO = """
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope">
          <s:Body><tds:GetDeviceInformationResponse xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
            <tds:Manufacturer>Fixture</tds:Manufacturer><tds:Model>Camera</tds:Model>
            <tds:SerialNumber>parity-1</tds:SerialNumber>
          </tds:GetDeviceInformationResponse></s:Body>
        </s:Envelope>
        """;

    @Test
    void distinguishesAuthenticationFromUnreachableAndReflectsConfirmedRecovery() throws IOException {
        var denied = new AtomicBoolean();
        var service = serve(0, denied);
        int port = service.getAddress().getPort();
        var network = new OnvifNetwork("127.0.0.1/32");
        var camera = new OnvifRegistry.Camera("camera", "Simulated camera", "media",
            "http://127.0.0.1:" + port + "/onvif/device_service");
        var registry = mock(OnvifRegistry.class);
        var credentials = mock(OnvifCredentialBook.class);
        when(registry.get(camera.id())).thenReturn(camera);
        var control = new OnvifPresence(registry, network, credentials, new OnvifSoap(network), false);
        try {
            var initial = control.get(camera.id()).getData();
            assertEquals("unknown", initial.state());
            assertNull(initial.lastSeenAt());
            var online = control.probe(camera.id(), null).getData();
            assertEquals("online", online.state());
            assertNotNull(online.lastSeenAt());
            assertEquals(online.checkedAt(), online.lastSeenAt());
            assertEquals(online, control.get(camera.id()).getData());
            denied.set(true);
            var reject = control.probe(camera.id(), null).getData();
            assertEquals("authentication-required", reject.state());
            assertEquals(0, reject.failedProbes());
            assertEquals(online.lastSeenAt(), reject.lastSeenAt());
        } finally {
            service.stop(0);
        }
        assertEquals("unreachable", control.probe(camera.id(), null).getData().state());
        assertEquals("offline", control.probe(camera.id(), null).getData().state());
        denied.set(false);
        var restarted = serve(port, denied);
        try {
            assertEquals("online", control.probe(camera.id(), null).getData().state());
            assertEquals(0, control.get(camera.id()).getData().failedProbes());
        } finally { restarted.stop(0); }
    }

    private static HttpServer serve(int port, AtomicBoolean denied) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/onvif/device_service", exchange -> {
            try (exchange) {
                String soap = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!soap.contains("GetDeviceInformation")) {
                    exchange.sendResponseHeaders(400, -1);
                } else if (denied.get()) {
                    exchange.sendResponseHeaders(401, -1);
                } else {
                    byte[] payload = INFO.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/soap+xml");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                }
            }
        });
        server.start();
        return server;
    }
}
