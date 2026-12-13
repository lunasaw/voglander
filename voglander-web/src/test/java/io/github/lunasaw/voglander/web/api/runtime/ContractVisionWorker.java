package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONWriter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** A single-use expectation on the separate fixture worker's loopback address in the isolated test container. */
final class ContractVisionWorker implements AutoCloseable {
    private final ContractHttp contract;
    private final String secret;
    private final HttpServer server;
    private final AtomicReference<Call> next = new AtomicReference<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    private record Call(String method, String uri, Map<String, ?> body, int status, byte[] bytes) {}

    ContractVisionWorker(ContractHttp contract, String secret) throws IOException {
        this.contract = contract;
        this.secret = secret;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 18889), 2);
        server.createContext("/", this::handle);
        server.start();
    }

    void expect(String key, String method, String uri, Map<String, ?> body) {
        var data = contract.expected(key).get("data");
        var response = JSON.toJSONBytes(data, JSONWriter.Feature.WriteNulls);
        assertTrue(next.compareAndSet(null, new Call(method, uri, body, 200, response)), "Unconsumed worker expectation");
    }

    void unavailable(String key, String uri) {
        var source = contract.expected(key);
        assertEquals(503, source.getIntValue("code"));
        var response = JSON.toJSONBytes(Map.of("message", source.get("msg")));
        assertTrue(next.compareAndSet(null, new Call("GET", uri, null, 503, response)));
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var call = next.getAndSet(null);
            try {
                assertNotNull(call, "Unexpected vision worker call");
                assertEquals(call.method, exchange.getRequestMethod());
                assertEquals(call.uri, exchange.getRequestURI().toString());
                var headers = exchange.getRequestHeaders();
                assertFalse(headers.containsKey("Authorization") || headers.containsKey("Cookie"));
                var token = headers.getFirst("X-Vision-Token");
                if (call.uri.startsWith("/task-fixture/")) assertTrue(secret.equals(token));
                else assertTrue(token == null);
                var bytes = exchange.getRequestBody().readAllBytes();
                if (call.body == null) assertEquals(0, bytes.length);
                else assertTrue(call.body.equals(JSON.parseObject(bytes)), "Unexpected synthetic worker payload");
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
                exchange.sendResponseHeaders(500, -1);
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(call.status, call.bytes.length);
            exchange.getResponseBody().write(call.bytes);
        }
    }

    void verify() {
        if (failure.get() != null) fail("Synthetic worker interaction failed", failure.get());
        assertNull(next.get(), "Expected a worker request");
    }

    @Override public void close() {
        server.stop(0);
        verify();
    }
}
