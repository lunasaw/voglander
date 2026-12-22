package io.github.lunasaw.voglander.web.api.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Local, reviewed expectations only. Requests must still go through the real controller. */
public final class SharedApifox {
    private static final JsonNode CONTRACT = load();

    private SharedApifox() {}

    public record Response(int status, String body) {}

    public static Response response(String binding, String method, String path) {
        int mockId = CONTRACT.path("bindings").required(binding).intValue();
        return response(mockId, method, path);
    }

    public static Response response(int mockId, String method, String path) {
        JsonNode rule = find("mocks", mockId);
        JsonNode endpoint = find("endpoints", rule.required("apiDetailId").intValue());
        assertTrue(method.equalsIgnoreCase(endpoint.required("method").textValue()), "Apifox method mismatch");
        assertEquals(path, endpoint.required("path").textValue(), "Apifox route mismatch");
        JsonNode response = rule.required("response");
        return new Response(response.required("code").intValue(), response.required("bodyData").textValue());
    }

    private static JsonNode find(String collection, int id) {
        for (JsonNode item : CONTRACT.required(collection)) {
            if (item.required("id").intValue() == id) return item;
        }
        throw new AssertionError("Missing Apifox " + collection + " ID " + id);
    }

    private static JsonNode load() {
        try (var lock = SharedApifox.class.getResourceAsStream("/apifox/shared/lock.json");
             var input = SharedApifox.class.getResourceAsStream("/apifox/shared/contract.json")) {
            assertNotNull(lock);
            assertNotNull(input);
            var mapper = new ObjectMapper();
            var metadata = mapper.readTree(lock);
            byte[] bytes = input.readAllBytes();
            assertEquals(metadata.required("sha256").textValue(),
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            var data = mapper.readTree(bytes);
            for (String key : new String[]{"projectId", "branchId", "version", "exportSha256"}) {
                assertEquals(metadata.required(key), data.required(key), key);
            }
            return data;
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot load shared Apifox contract", e);
        }
    }
}
