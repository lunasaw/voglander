package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class OnvifLabPersonWorkerTest {
    @Test void requiresTransientAuthorizationAndRejectsStoredEvidence() throws Exception {
        var at = Instant.parse("2026-12-05T09:42:00Z");
        byte[] jpeg = {(byte)0xff, (byte)0xd8, (byte)0xff, 0x01};
        String token = "synthetic-test-internal-token-only";
        var mode = new AtomicReference<String>();
        var suppliedToken = new AtomicReference<String>();
        var suppliedImage = new AtomicReference<byte[]>();
        var body = new AtomicReference<>("""
            {"samples":[{"verdict":"HIT","occurredAt":"2026-12-05T09:42:00Z",
              "score":0.81,"box":{"x":1,"y":2,"width":13,"height":27}}]}
            """);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test", exchange -> {
            mode.set(exchange.getRequestHeaders().getFirst("X-Vision-Mode"));
            suppliedToken.set(exchange.getRequestHeaders().getFirst("X-Vision-Token"));
            suppliedImage.set(exchange.getRequestBody().readAllBytes());
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/test");
            var worker = new OnvifLabPersonWorker(uri, token);
            try (var snapshot = new SnapshotContent(new ByteArrayInputStream(jpeg), jpeg.length, at, () -> {})) {
                var result = worker.inspect(snapshot);
                assertEquals("lab", mode.get());
                assertEquals(token, suppliedToken.get());
                assertArrayEquals(jpeg, suppliedImage.get());
                assertEquals("HIT", result.verdict());
                assertEquals(at, result.capturedAt());
                assertEquals(27, result.box().height());
            }
            body.set("""
                {"samples":[{"verdict":"HIT","occurredAt":"2026-12-05T09:42:00Z","still":"unexpected.jpg"}]}
                """);
            try (var snapshot = new SnapshotContent(new ByteArrayInputStream(jpeg), jpeg.length, at, () -> {})) {
                assertThrows(IOException.class, () -> worker.inspect(snapshot));
            }
        } finally {
            server.stop(0);
        }
    }
}
