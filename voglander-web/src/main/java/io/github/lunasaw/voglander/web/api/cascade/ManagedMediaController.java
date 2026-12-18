package io.github.lunasaw.voglander.web.api.cascade;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedPeer;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSettings;
import io.github.lunasaw.voglander.service.cascade.ManagedCascadeExchange;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** This listener requires the servlet container's authenticated client certificate, never a forwarded header. */
@RestController
@ConditionalOnProperty(name = ManagedProtocol.ENABLED, havingValue = "true")
public class ManagedMediaController {
    private static final int MAX_BYTES = 16384;
    private final ObjectMapper json = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
    private final byte[] pin;
    private final ManagedCascadeExchange exchange;

    public ManagedMediaController(ManagedSettings settings, ManagedCascadeExchange exchange) {
        this.pin = HexFormat.of().parseHex(settings.peerPin);
        this.exchange = exchange;
    }

    @PostMapping(ManagedProtocol.ROOT + "{attempt}/{operation:identity|prepare|proof}")
    public ResponseEntity<ManagedPeer.Answer> command(HttpServletRequest request, @PathVariable("attempt") String attempt,
                                                       @PathVariable("operation") String operation) {
        if (!authenticated(request)) return reject(403);
        try {
            UUID id = UUID.fromString(attempt);
            if (!id.toString().equals(attempt) || request.getContentLengthLong() > MAX_BYTES
                || !"application/json".equalsIgnoreCase(request.getContentType())) return reject(400);
            byte[] input = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (input.length > MAX_BYTES) return reject(413);
            var query = json.readValue(input, ManagedPeer.Query.class);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(exchange.exchange(id, operation, query));
        } catch (java.io.IOException | IllegalArgumentException invalid) {
            return reject(400);
        } catch (RuntimeException unavailable) {
            return reject(409);
        }
    }

    private boolean authenticated(HttpServletRequest request) {
        if (!request.isSecure() || !(request.getAttribute("jakarta.servlet.request.X509Certificate")
            instanceof X509Certificate[] chain) || chain.length == 0 || chain[0] == null) return false;
        try {
            chain[0].checkValidity();
            return MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()));
        } catch (GeneralSecurityException refused) {
            return false;
        }
    }

    private ResponseEntity<ManagedPeer.Answer> reject(int status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }
}
