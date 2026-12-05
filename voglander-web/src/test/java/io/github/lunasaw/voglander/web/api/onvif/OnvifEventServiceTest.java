package io.github.lunasaw.voglander.web.api.onvif;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class OnvifEventServiceTest {
    private static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl";
    private static final String EVENTS = "http://www.onvif.org/ver10/events/wsdl";
    private static final String NOTIFY = "http://docs.oasis-open.org/wsn/b-2";
    private static final String TIMES = "<n:CurrentTime>2026-12-05T05:00:00Z</n:CurrentTime>"
        + "<n:TerminationTime>2026-12-05T05:02:00Z</n:TerminationTime>";
    private static final Pattern OP = Pattern.compile("/([A-Za-z]+?)(?:Request)?\"$");

    @Test
    void lifecycleRequiresDeviceEvidenceAndSeparatesOperators() throws Exception {
        List<String> commands = new ArrayList<>();
        try (var fixture = new Fixture((exchange, origin, operation) -> {
            commands.add(operation);
            switch (operation) {
                case "GetServices" -> advertise(exchange, origin + "/events");
                case "CreatePullPointSubscription" -> reply(exchange, EVENTS, operation,
                    "<n:SubscriptionReference><wsa:Address>" + origin + "/subscription/1</wsa:Address></n:SubscriptionReference>" + TIMES);
                case "PullMessages" -> reply(exchange, EVENTS, operation, TIMES
                    + "<wsnt:NotificationMessage><wsnt:Topic>Motion</wsnt:Topic><wsnt:Message>"
                    + "<tt:Message UtcTime=\"2026-12-05T05:00:01Z\"><tt:Data>"
                    + "<tt:SimpleItem Name=\"IsMotion\" Value=\"true\"/></tt:Data></tt:Message>"
                    + "</wsnt:Message></wsnt:NotificationMessage>");
                case "Renew" -> reply(exchange, NOTIFY, operation, "<n:TerminationTime>2026-12-05T05:03:00Z</n:TerminationTime>");
                case "Unsubscribe" -> reply(exchange, NOTIFY, operation, "");
                default -> exchange.sendResponseHeaders(400, -1);
            }
        })) {
            var clock = Clock.fixed(Instant.parse("2026-12-05T18:00:00Z"), ZoneOffset.UTC);
            var service = new OnvifEventService(new OnvifNetwork("127.0.0.1/32"),
                new io.github.lunasaw.onvif.client.OnvifClient(Duration.ofSeconds(5)), clock);
            var camera = camera(fixture.origin);
            assertEquals("IDLE", service.state(camera, "a").status());
            var created = service.subscribe(camera, "a", null);
            assertEquals("ACTIVE", created.status());
            assertEquals(clock.millis() + 120_000, created.expiresAt());
            assertTrue(created.notices().isEmpty(), "A subscribe reply is not a received event");
            assertEquals("IDLE", service.state(camera, "b").status());
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.pull(camera, "b", null)).getStatusCode());
            assertEquals("true", service.pull(camera, "a", null).notices().get(0).data().get("IsMotion"));
            assertEquals(clock.millis() + 180_000, service.renew(camera, "a", null).expiresAt());
            assertEquals("CLOSED", service.unsubscribe(camera, "a", null).status());
            assertEquals("CLOSED", service.state(camera, "a").status());
            assertEquals(List.of("GetServices", "CreatePullPointSubscription", "PullMessages", "Renew", "Unsubscribe"), commands);
        }
    }

    @Test
    void doesNotFollowAlternatePortOrClaimUnsupportedDeviceIsActive() throws Exception {
        try (var fixture = new Fixture((exchange, origin, operation) -> advertise(exchange, origin.replaceFirst(":\\d+$", ":9") + "/events"))) {
            var service = new OnvifEventService(new OnvifNetwork("127.0.0.1/32"));
            var camera = camera(fixture.origin);
            assertEquals(HttpStatus.BAD_GATEWAY, assertThrows(ResponseStatusException.class,
                () -> service.subscribe(camera, "a", null)).getStatusCode());
            assertEquals("IDLE", service.state(camera, "a").status());
        }
        try (var fixture = new Fixture((exchange, origin, operation) -> reply(exchange, DEVICE, "GetServices", ""))) {
            var service = new OnvifEventService(new OnvifNetwork("127.0.0.1/32"));
            var camera = camera(fixture.origin);
            assertEquals("UNSUPPORTED", service.subscribe(camera, "a", null).status());
        }
    }

    @Test
    void independentlyPublishedSimulatorExercisesActualEventsAndAuth() throws Exception {
        String serverJar = System.getenv("ONVIF_EVENT_TEST_SERVER_JAR");
        assumeTrue(serverJar != null && !serverJar.isBlank(), "Set ONVIF_EVENT_TEST_SERVER_JAR for published simulator E2E");
        ProcessBuilder builder = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-jar", serverJar,
            "--bind", "127.0.0.1", "--main-rtsp", "rtsp://127.0.0.1:8554/main",
            "--sub-rtsp", "rtsp://127.0.0.1:8554/sub", "--username", "fixture-admin");
        builder.environment().put("ONVIF_LAB_PASSWORD", "fixture-password");
        Process process = builder.redirectErrorStream(true).start();
        try (var output = process.inputReader()) {
            String ready = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return output.readLine(); }
                catch (IOException ex) { return null; }
            }).get(8, TimeUnit.SECONDS);
            assertNotNull(ready);
            var match = Pattern.compile("\"endpoint\":\"(http://127[.]0[.]0[.]1:[0-9]+/[^\"]+)\"").matcher(ready);
            assertTrue(match.find(), "Simulator must publish a loopback endpoint");
            var camera = new OnvifRegistry.Camera("loopback", "fixture", "node", match.group(1));
            var service = new OnvifEventService(new OnvifNetwork("127.0.0.1/32"));
            var auth = new OnvifSoap.Credentials("fixture-admin", "fixture-password");
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, assertThrows(ResponseStatusException.class, () ->
                service.subscribe(camera, "owner", new OnvifSoap.Credentials("fixture-admin", "wrong"))).getStatusCode());
            assertEquals("IDLE", service.state(camera, "owner").status());
            assertEquals("ACTIVE", service.subscribe(camera, "owner", auth).status());
            var received = service.pull(camera, "owner", auth);
            assertEquals(List.of("false", "true"), received.notices().stream().map(n -> n.data().get("IsMotion")).toList());
            assertEquals(received.notices(), service.pull(camera, "owner", auth).notices(), "Empty polls must not fabricate hits");
            assertTrue(service.renew(camera, "owner", auth).expiresAt() > received.expiresAt());
            assertEquals("CLOSED", service.unsubscribe(camera, "owner", auth).status());
        } finally {
            process.destroy();
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        }
    }

    private static OnvifRegistry.Camera camera(String origin) {
        return new OnvifRegistry.Camera("camera-1", "fixture", "node", origin + "/device");
    }

    private static void advertise(HttpExchange exchange, String endpoint) throws IOException {
        reply(exchange, DEVICE, "GetServices", "<n:Service><n:Namespace>" + EVENTS + "</n:Namespace><n:XAddr>"
            + endpoint + "</n:XAddr></n:Service>");
    }

    private static void reply(HttpExchange exchange, String ns, String operation, String result) throws IOException {
        byte[] body = ("<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:n=\"" + ns
            + "\" xmlns:wsa=\"http://www.w3.org/2005/08/addressing\" xmlns:wsnt=\"" + NOTIFY
            + "\" xmlns:tt=\"http://www.onvif.org/ver10/schema\"><s:Body><n:" + operation + "Response>" + result
            + "</n:" + operation + "Response></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/soap+xml");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange, String origin, String operation) throws IOException;
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final String origin;
        Fixture(Handler handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            origin = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    var match = OP.matcher(exchange.getRequestHeaders().getFirst("Content-Type"));
                    if (match.find()) handler.handle(exchange, origin, match.group(1));
                    else exchange.sendResponseHeaders(400, -1);
                }
            });
            server.start();
        }

        @Override public void close() {
            server.stop(0);
        }
    }
}
