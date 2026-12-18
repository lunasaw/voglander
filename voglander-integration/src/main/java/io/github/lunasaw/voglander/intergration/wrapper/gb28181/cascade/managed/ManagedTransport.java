package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Only configured origins are reachable. The peer's leaf pin is checked before writing the body. */
@Component
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public final class ManagedTransport {
    private static final int MAX_BYTES = 16384;
    private final ObjectMapper json = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final URI node;
    private final URI peer;
    private final byte[] peerPin;
    private final byte[] nodePin;
    private final SSLContext tls;
    private final String site;
    private final String hmac;

    public ManagedTransport(ManagedSettings settings, Environment env) throws GeneralSecurityException, IOException {
        site = settings.site;
        node = origin(env.getRequiredProperty(PREFIX + "node-url"));
        peer = origin(env.getRequiredProperty(PREFIX + "peer-url"));
        peerPin = HexFormat.of().parseHex(settings.peerPin);
        nodePin = HexFormat.of().parseHex(env.getRequiredProperty(PREFIX + "node-cert-sha256"));
        if (nodePin.length != 32 || peerPin.length != 32 || MessageDigest.isEqual(peerPin, nodePin) || node.equals(peer)) {
            throw new IllegalArgumentException("Distinct TLS identities required");
        }
        hmac = env.getProperty("voglander.command.affinity-route.enabled", Boolean.class, false)
            ? env.getRequiredProperty("gateway.internal-auth.shared-secret") : null;
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(load(env, "key"), env.getRequiredProperty(PREFIX + "key-password").toCharArray());
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(load(env, "trust"));
        tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
    }

    private static KeyStore load(Environment env, String store) throws IOException, GeneralSecurityException {
        var result = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(Path.of(env.getRequiredProperty(PREFIX + store + "-store")))) {
            result.load(in, env.getRequiredProperty(PREFIX + store + "-password").toCharArray());
        }
        return result;
    }

    public <T> T toPeer(String path, Object request, Class<T> response) {
        if (!path.startsWith(ROOT)) throw new IllegalArgumentException("Invalid peer path");
        return post(peer.resolve(path), peerPin, request, response, true);
    }

    public <T> T toNode(Object request, Class<T> response) {
        return post(node.resolve("/v1/media"), nodePin, request, response, false);
    }

    private <T> T post(URI target, byte[] pin, Object request, Class<T> response, boolean remoteSite) {
        try {
            var connection = (HttpsURLConnection) target.toURL().openConnection(Proxy.NO_PROXY);
            try {
                byte[] body = json.writeValueAsBytes(request);
                if (body.length > MAX_BYTES) throw new IOException();
                connection.setSSLSocketFactory(tls.getSocketFactory());
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setConnectTimeout(2000);
                connection.setReadTimeout(remoteSite ? 5000 : 12000);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", "application/json");
                if (remoteSite && hmac != null) sign(connection);
                connection.connect();
                var cert = connection.getServerCertificates()[0];
                if (!MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()))) {
                    throw new GeneralSecurityException();
                }
                try (var out = connection.getOutputStream()) {
                    out.write(body);
                }
                if (connection.getResponseCode() != 200) throw new IOException();
                try (var in = connection.getInputStream()) {
                    byte[] reply = in.readNBytes(MAX_BYTES + 1);
                    if (reply.length > MAX_BYTES) throw new IOException();
                    return json.readValue(reply, response);
                }
            } finally {
                connection.disconnect();
            }
        } catch (IOException | GeneralSecurityException failure) {
            throw new IllegalStateException("Managed media attestation unavailable");
        }
    }

    private void sign(HttpsURLConnection connection) throws GeneralSecurityException {
        var timestamp = Long.toString(System.currentTimeMillis());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmac.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        connection.setRequestProperty("X-Internal-Ts", timestamp);
        connection.setRequestProperty("X-Node-Id", site);
        connection.setRequestProperty("X-Internal-Sig", HexFormat.of().formatHex(
            mac.doFinal((site + ":" + timestamp).getBytes(StandardCharsets.UTF_8))));
    }
}
