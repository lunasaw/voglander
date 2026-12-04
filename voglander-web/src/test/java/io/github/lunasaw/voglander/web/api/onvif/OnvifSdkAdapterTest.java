package io.github.lunasaw.voglander.web.api.onvif;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class OnvifSdkAdapterTest {
    private static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl";
    private static final String MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    private static final String RTSP = "rtsp://127.0.0.1:8554/live/sub";
    private static final Pattern ACTION = Pattern.compile("/(Get[A-Za-z]+)\"$");

    @Test
    void inspectAndResolveShareMediaAddressAndRejectExternalAddresses() throws Exception {
        HttpServer peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String origin = "http://127.0.0.1:" + peer.getAddress().getPort();
        List<String> operations = Collections.synchronizedList(new ArrayList<>());
        URI endpoint = URI.create(origin + "/device");
        peer.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                Matcher match = ACTION.matcher(exchange.getRequestHeaders().getFirst("Content-Type"));
                if (!match.find()) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                String command = match.group(1);
                operations.add(command);
                switch (command) {
                    case "GetDeviceInformation" -> reply(exchange, DEVICE, command, "<n:Model>Fixture</n:Model>");
                    case "GetServices" -> reply(exchange, DEVICE, command, "<n:Service><n:Namespace>" + MEDIA
                        + "</n:Namespace><n:XAddr>" + origin + "/media</n:XAddr></n:Service>");
                    case "GetProfiles" -> reply(exchange, MEDIA, command, "<n:Profiles token=\"sub\"><n:Name>Sub</n:Name></n:Profiles>");
                    case "GetStreamUri" -> reply(exchange, MEDIA, command, "<n:Uri>" + RTSP + "</n:Uri>");
                    default -> exchange.sendResponseHeaders(400, -1);
                }
            }
        });
        peer.start();
        try {
            var adapter = new OnvifSoap(new OnvifNetwork("127.0.0.1/32"));
            var found = adapter.inspect(endpoint, null);
            assertEquals("Fixture", found.model());
            assertEquals("sub", found.profiles().get(0).token());
            assertEquals(URI.create(RTSP), adapter.stream(endpoint, "sub", null));
            assertEquals(URI.create(RTSP), adapter.stream(endpoint, "sub", null));
            assertEquals(List.of("GetDeviceInformation", "GetServices", "GetProfiles", "GetStreamUri", "GetStreamUri"), operations);
            assertThrows(ResponseStatusException.class,
                () -> adapter.stream(URI.create("http://192.0.2.1/device"), "sub", null));
            assertEquals(5, operations.size());
        } finally {
            peer.stop(0);
        }
    }

    private static void reply(HttpExchange exchange, String ns, String command, String data) throws IOException {
        byte[] body = ("<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:n=\"" + ns
            + "\"><s:Body><n:" + command + "Response>" + data + "</n:" + command
            + "Response></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/soap+xml");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }
}
