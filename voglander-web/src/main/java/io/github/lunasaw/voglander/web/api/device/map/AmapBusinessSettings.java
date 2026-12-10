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
import org.springframework.web.server.ResponseStatusException;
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

    record Config(String webKey, String securityCode, boolean managed) {
        boolean ready() { return webKey.matches(WEB) && securityCode.matches(CODE); }
    }

    public boolean browserCredentialsConfigured() { return current().ready(); }

    public Config current() {
        if (path == null || Files.notExists(path)) return fallback;
        try {
            if (Files.size(path) > 512) throw new IOException();
            var lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            if (lines.size() != 2 || !lines.get(0).matches(WEB)) throw new IOException();
            String secret = lines.get(1).isEmpty() ? fallback.securityCode() : crypt(lines.get(1), false);
            if (!secret.isEmpty() && !secret.matches(CODE)) throw new IOException();
            return new Config(lines.get(0), secret, true);
        } catch (Exception failed) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "高德配置暂不可读取");
        }
    }

    public synchronized void save(String key, String code) {
        key = key == null ? "" : key.strip();
        code = code == null ? "" : code.strip();
        if (!key.matches(WEB) || (!code.isEmpty() && !code.matches(CODE))) {
            throw new ResponseStatusException(BAD_REQUEST, "请输入有效的高德 Web API Key；安全密钥须为 32 位十六进制字符");
        }
        if (path == null) throw new ResponseStatusException(SERVICE_UNAVAILABLE, "设置存储不可用");
        if (!code.isEmpty() && encryptionSecret.length() < 32) {
            throw new ResponseStatusException(CONFLICT, "请先在部署环境配置服务端加密密钥");
        }
        Path temp = null;
        try {
            String sealed = Files.exists(path) && code.isEmpty() ? readSealed() : "";
            if (!code.isEmpty()) sealed = crypt(code, true);
            Files.createDirectories(path.getParent());
            temp = Files.createTempFile(path.getParent(), "amap-settings-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(temp, List.of(key, sealed), StandardCharsets.UTF_8);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception failed) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "无法保存高德配置");
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }

    private Path routePath() {
        return path == null ? null : path.resolveSibling(path.getFileName() + ".route");
    }

    @Override
    public String routeServiceKey() {
        Path route = routePath();
        if (route == null || Files.notExists(route)) return "";
        try {
            if (Files.size(route) > 256) throw new IOException();
            String value = crypt(Files.readString(route, StandardCharsets.US_ASCII), false, true);
            if (!value.matches(CODE)) throw new IOException();
            return value;
        } catch (Exception ignored) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "高德路线配置暂不可读取");
        }
    }

    public synchronized void saveRouteServiceKey(String value) {
        String credential = value == null ? "" : value.strip();
        if (!credential.matches(CODE)) {
            throw new ResponseStatusException(BAD_REQUEST, "请输入 32 位高德 Web 服务 Key，不是 JS API Key 或安全密钥");
        }
        Path route = routePath();
        if (route == null || encryptionSecret.length() < 32) {
            throw new ResponseStatusException(CONFLICT, "高德路线加密存储未配置");
        }
        Path temp = null;
        try {
            Files.createDirectories(route.getParent());
            temp = Files.createTempFile(route.getParent(), "amap-route-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(temp, crypt(credential, true, true), StandardCharsets.US_ASCII);
            Files.move(temp, route, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "无法保存高德路线配置");
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }

    public synchronized void clearRouteServiceKey() {
        Path route = routePath();
        if (route == null) throw new ResponseStatusException(SERVICE_UNAVAILABLE, "高德路线设置存储不可用");
        try {
            Files.deleteIfExists(route);
        } catch (IOException ignored) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "无法移除高德路线配置");
        }
    }

    private String readSealed() throws IOException {
        if (Files.size(path) > 512) throw new IOException();
        var lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.size() != 2) throw new IOException();
        return lines.get(1);
    }

    private String crypt(String value, boolean encrypt) throws Exception {
        return crypt(value, encrypt, false);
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
