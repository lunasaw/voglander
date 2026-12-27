package io.github.lunasaw.voglander.web.api.business.sip;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Component
public class SipBusinessSettings {
    public record Metadata(String serverHost, int serverPort, String serverId, String deviceId,
                           boolean passwordConfigured, String revision, String state) {}
    public record Update(String serverHost, int serverPort, String serverId, String deviceId,
                         String expectedRevision,
                         @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String password) {
        @Override public String toString() { return "SipBusinessSettings.Update"; }
    }

    record Stored(String host, int port, String server, String device, String revision, String storedPassword) {
        @Override public String toString() { return "SipBusinessSettings.Stored"; }
    }

    // ':' is outside the legacy Base64 alphabet. Unmarked files must still authenticate.
    private static final String PLAIN_PREFIX = "plain:";
    private static final String NETWORK_NAME = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*";
    private final Path path;
    private final String legacyKey;
    private final Stored effective;
    private final String effectivePassword;
    private final int commandPort;

    public SipBusinessSettings(String file, String key, String host, int port, String server, String device, String password) {
        this(file, key, host, port, server, device, password, "0", 5061);
    }

    @Autowired
    public SipBusinessSettings(
        @Value("${voglander.business-settings.sip-file:${user.home}/.voglander/sip-settings}") String file,
        @Value("${VOG_JWT_SECRET:}") String legacyKey,
        @Value("${voglander.external-simulator.server-host:127.0.0.1}") String host,
        @Value("${sip.server.port:5060}") int port,
        @Value("${sip.server.server-id:${sip.server.serverId:34020000002000000001}}") String server,
        @Value("${voglander.external-simulator.device-id:34020000001320000321}") String device,
        @Value("${sip.server.password:}") String password,
        @Value("${voglander.business-settings.effective-sip-revision:0}") String effectiveRevision,
        @Value("${sip.client.port:5061}") int commandPort) {
        this.commandPort = commandPort;
        this.path = file.isBlank() ? null : Path.of(file).toAbsolutePath();
        this.legacyKey = legacyKey;
        this.effective = new Stored(host, port, server, device, effectiveRevision, "");
        this.effectivePassword = password == null ? "" : password.stripTrailing();
    }

    public Metadata read() { return metadata(readStored(path).orElse(effective)); }

    public String reveal() {
        var stored = readStored(path).orElse(effective);
        String value = password(stored);
        if (value.isBlank()) throw new ResponseStatusException(CONFLICT, "尚未配置 SIP Server 口令");
        return value;
    }

    public synchronized Metadata write(Update input) {
        if (path == null) throw unavailable();
        validate(input);
        requireSeparatePort(input.serverPort(), commandPort);
        var current = readStored(path).orElse(effective);
        if (!current.revision().equals(input.expectedRevision())) {
            throw new ResponseStatusException(CONFLICT, "配置已改变，请重新读取");
        }
        // Validate even when replacing the password, so a corrupt file is never overwritten.
        if (!current.storedPassword().isEmpty()) password(current);
        String next;
        try { next = Long.toString(Math.addExact(Long.parseLong(current.revision()), 1)); }
        catch (ArithmeticException e) { throw unavailable(); }
        String password = input.password();
        if (password != null && !validPassword(password)) {
            throw new ResponseStatusException(BAD_REQUEST, "SIP Server 口令格式无效");
        }
        String storedPassword = password == null ? current.storedPassword() : PLAIN_PREFIX + password;
        Stored value = new Stored(input.serverHost(), input.serverPort(), input.serverId(), input.deviceId(), next, storedPassword);
        Path pending = null;
        try {
            Files.createDirectories(path.getParent());
            pending = Files.createTempFile(path.getParent(), "sip-settings-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(pending, List.of(value.revision(), value.host(), Integer.toString(value.port()),
                value.server(), value.device(), value.storedPassword()), StandardCharsets.UTF_8);
            Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) { throw unavailable(); }
        finally { if (pending != null) try { Files.deleteIfExists(pending); } catch (Exception ignored) {} }
        return metadata(value);
    }

    static java.util.Optional<Stored> readStored(Path file) {
        if (file == null || Files.notExists(file)) return java.util.Optional.empty();
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 2048) throw unavailable();
            var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.size() != 6) throw unavailable();
            Stored s = new Stored(lines.get(1), Integer.parseInt(lines.get(2)), lines.get(3), lines.get(4), lines.get(0), lines.get(5));
            validate(new Update(s.host(), s.port(), s.server(), s.device(), s.revision(), null));
            return java.util.Optional.of(s);
        } catch (Exception e) { throw unavailable(); }
    }

    private Metadata metadata(Stored s) {
        return new Metadata(s.host(), s.port(), s.server(), s.device(),
            !password(s).isBlank(), s.revision(), s.revision().equals(effective.revision()) ? "active" : "pending");
    }

    private String password(Stored s) {
        return s.storedPassword().isEmpty() ? effectivePassword : readPassword(s.storedPassword(), legacyKey);
    }

    static String readPassword(String stored, String legacyKey) {
        String password = stored.startsWith(PLAIN_PREFIX)
            ? stored.substring(PLAIN_PREFIX.length()) : decryptLegacy(stored, legacyKey);
        if (!validPassword(password)) throw unavailable();
        return password;
    }

    // ServerStart binds both the registrar and command client even in a non-lab deployment.
    static void requireSeparatePort(int port, int commandPort) {
        if (port == commandPort) {
            throw new ResponseStatusException(BAD_REQUEST, "SIP Server 端口不能与客户端命令端口相同");
        }
    }

    private static boolean validPassword(String password) {
        // The stored value is fed back to Spring as a property at boot. Keep it literal.
        return !password.isBlank() && password.length() <= 128 && password.equals(password.stripTrailing())
            && !password.contains("${") && !password.contains("#{")
            && password.codePoints().noneMatch(Character::isISOControl);
    }

    private static void validate(Update x) {
        if (x == null || x.serverHost() == null || x.serverHost().length() > 253 || !x.serverHost().matches(NETWORK_NAME) ||
            x.serverPort() < 1 || x.serverPort() > 65535 || x.serverId() == null || !x.serverId().matches("[0-9]{20}") ||
            x.deviceId() == null || !x.deviceId().matches("[0-9]{10}132[0-9]{7}") ||
            Objects.equals(x.serverId(), x.deviceId()) || x.expectedRevision() == null ||
            !x.expectedRevision().matches("0|[1-9][0-9]{0,18}")) {
            throw new ResponseStatusException(BAD_REQUEST, "SIP Server 地址、端口、标识或版本无效");
        }
        try { Long.parseLong(x.expectedRevision()); }
        catch (NumberFormatException e) { throw new ResponseStatusException(BAD_REQUEST, "配置版本无效"); }
    }

    private static String decryptLegacy(String value, String secret) {
        try {
            if (secret.length() < 32) throw unavailable();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                ("voglander-sip-server-settings:v1:" + secret).getBytes(StandardCharsets.UTF_8));
            var key = new SecretKeySpec(digest, "AES");
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] packed = Base64.getDecoder().decode(value);
            if (packed.length < 28) throw unavailable();
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, packed, 0, 12));
            return new String(cipher.doFinal(packed, 12, packed.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) { throw unavailable(); }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "SIP 设置暂不可用");
    }
}
