package io.github.lunasaw.voglander.web.api.device.map;

import java.io.IOException;
import io.github.lunasaw.voglander.service.tianyan.TianyanReferenceRoutes.RuntimeCredential;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import static io.github.lunasaw.voglander.web.api.device.map.AmapProblem.*;
import static org.springframework.http.HttpStatus.*;

@Component
public class AmapBusinessSettings implements RuntimeCredential {
    private static final String WEB = "[A-Za-z0-9_]{8,128}";
    private static final String CODE = "[A-Fa-f0-9]{32}";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path path;
    private final String encryptionSecret;
    private final Config fallback;

    public AmapBusinessSettings(@Value("${voglander.device-map.amap-web-key:}") String webKey,
        @Value("${voglander.device-map.amap-security-code:}") String securityCode,
        @Value("${voglander.business-settings.amap-file:${user.home}/.voglander/amap-settings}") String file,
        @Value("${VOG_JWT_SECRET:}") String encryptionSecret) {
        this.path = file.isBlank() ? null : Path.of(file).toAbsolutePath();
        this.fallback = new Config(webKey.strip(), securityCode.strip(), false);
        this.encryptionSecret = encryptionSecret;
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AmapBusinessSettings.class);
    private final java.util.Map<AmapProblem, Long> lastWarning = new java.util.EnumMap<>(AmapProblem.class);

    record Config(String webKey, String securityCode, boolean managed, AmapProblem problem) {
        Config(String webKey, String securityCode, boolean managed) {
            this(webKey, securityCode, managed, null);
        }

        boolean ready() { return problem == null && webKey.matches(WEB) && securityCode.matches(CODE); }
        @Override public String toString() { return "Config[redacted]"; }
    }

    public boolean browserCredentialsConfigured() { return current().ready(); }

    private synchronized void warn(AmapProblem problem) {
        long now = System.nanoTime();
        Long previous = lastWarning.get(problem);
        if (previous == null || now - previous >= java.util.concurrent.TimeUnit.MINUTES.toNanos(1)) {
            lastWarning.put(problem, now);
            LOG.warn("{}", problem.name());
        }
    }

    private Failure failure(AmapProblem problem) {
        warn(problem);
        return new Failure(problem, problem.status);
    }

    private boolean present(Path file, AmapProblem problem) {
        if (file == null || Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw failure(problem);
        return true;
    }

    private List<String> readMap() {
        if (!present(path, AMAP_SETTINGS_UNREADABLE)) return List.of();
        try {
            if (Files.size(path) > 512) throw new IOException();
            var lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            if (lines.size() != 2 || !lines.get(0).matches(WEB)) throw new IOException();
            return lines;
        } catch (IOException failed) {
            throw failure(AMAP_SETTINGS_UNREADABLE);
        }
    }

    private Config snapshot(String key, String sealed) {
        if (sealed.isEmpty()) {
            String code = fallback.securityCode();
            if (!code.isEmpty() && !code.matches(CODE)) throw failure(AMAP_SETTINGS_UNREADABLE);
            return new Config(key, code, true);
        }
        AmapProblem problem = SERVER_SECRET_MISSING;
        if (encryptionSecret.length() >= 32) {
            try {
                String code = crypt(sealed, false, false);
                if (code.matches(CODE)) return new Config(key, code, true);
            } catch (Exception unreadable) {
                // Never substitute deployment credentials for an unreadable managed value.
            }
            problem = AMAP_SECURITY_CODE_UNREADABLE;
        }
        warn(problem);
        return new Config(key, "", true, problem);
    }

    public synchronized Config current() {
        var lines = readMap();
        return lines.isEmpty() ? fallback : snapshot(lines.get(0), lines.get(1));
    }

    public synchronized Config save(String key, String code) {
        key = key == null ? "" : key.strip();
        code = code == null ? "" : code.strip();
        if (!key.matches(WEB) || (!code.isEmpty() && !code.matches(CODE))) throw failure(AMAP_INPUT_INVALID);
        if (path == null) throw failure(AMAP_SETTINGS_WRITE_FAILED);
        var old = readMap();
        String sealed = code.isEmpty() ? (old.isEmpty() ? "" : old.get(1)) : seal(code, false);
        Config candidate = snapshot(key, sealed);
        if (candidate.problem() != null) throw new Failure(candidate.problem(), candidate.problem().status);
        replace(path, key + "\n" + sealed + "\n", AMAP_SETTINGS_WRITE_FAILED);
        return candidate;
    }

    private Path routePath() {
        return path == null ? null : path.resolveSibling(path.getFileName() + ".route");
    }

    @Override
    public synchronized String routeServiceKey() {
        Path route = routePath();
        if (!present(route, AMAP_ROUTE_SETTINGS_UNREADABLE)) return "";
        if (encryptionSecret.length() < 32) {
            warn(SERVER_SECRET_MISSING);
            throw new Failure(SERVER_SECRET_MISSING, SERVICE_UNAVAILABLE);
        }
        try {
            if (Files.size(route) > 256) throw new IOException();
            String value = crypt(Files.readString(route, StandardCharsets.US_ASCII), false, true);
            if (!value.matches(CODE)) throw new IOException();
            return value;
        } catch (Exception ignored) {
            throw failure(AMAP_ROUTE_SETTINGS_UNREADABLE);
        }
    }

    public synchronized void saveRouteServiceKey(String value) {
        String credential = value == null ? "" : value.strip();
        if (!credential.matches(CODE)) throw failure(AMAP_ROUTE_INPUT_INVALID);
        Path route = routePath();
        if (route == null) throw failure(AMAP_ROUTE_WRITE_FAILED);
        present(route, AMAP_ROUTE_WRITE_FAILED);
        replace(route, seal(credential, true), AMAP_ROUTE_WRITE_FAILED);
    }

    public synchronized void clearRouteServiceKey() {
        Path route = routePath();
        if (route == null) throw failure(AMAP_ROUTE_WRITE_FAILED);
        if (!present(route, AMAP_ROUTE_WRITE_FAILED)) return;
        try {
            Files.deleteIfExists(route);
        } catch (IOException ignored) {
            throw failure(AMAP_ROUTE_WRITE_FAILED);
        }
    }

    private String seal(String value, boolean route) {
        if (encryptionSecret.length() < 32) throw failure(SERVER_SECRET_MISSING);
        try {
            String sealed = crypt(value, true, route);
            if (!value.equals(crypt(sealed, false, route))) throw new IOException();
            return sealed;
        } catch (Exception failed) {
            throw failure(route ? AMAP_ROUTE_WRITE_FAILED : AMAP_SETTINGS_WRITE_FAILED);
        }
    }

    private void replace(Path target, String content, AmapProblem problem) {
        Path temp = null;
        try {
            Files.createDirectories(target.getParent());
            temp = Files.createTempFile(target.getParent(), "amap-settings-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | UnsupportedOperationException failed) {
            throw failure(problem);
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }

    private String crypt(String value, boolean encrypt, boolean route) throws Exception {
        if (encryptionSecret.length() < 32) throw new IllegalStateException();
        String domain = route ? "voglander-amap-route-settings-v1:" : "voglander-amap-business-settings-v1:";
        byte[] key = MessageDigest.getInstance("SHA-256").digest(
            (domain + encryptionSecret).getBytes(StandardCharsets.UTF_8));
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        var spec = new SecretKeySpec(key, "AES");
        if (encrypt) {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            cipher.init(Cipher.ENCRYPT_MODE, spec, new GCMParameterSpec(128, nonce));
            byte[] sealed = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] payload = java.util.Arrays.copyOf(nonce, nonce.length + sealed.length);
            System.arraycopy(sealed, 0, payload, nonce.length, sealed.length);
            return Base64.getEncoder().encodeToString(payload);
        }
        byte[] payload = Base64.getDecoder().decode(value);
        if (payload.length < 28) throw new IllegalArgumentException();
        cipher.init(Cipher.DECRYPT_MODE, spec, new GCMParameterSpec(128, payload, 0, 12));
        return new String(cipher.doFinal(payload, 12, payload.length - 12), StandardCharsets.UTF_8);
    }
}
