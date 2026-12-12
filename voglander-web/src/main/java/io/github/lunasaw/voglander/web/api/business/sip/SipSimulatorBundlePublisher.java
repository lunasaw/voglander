package io.github.lunasaw.voglander.web.api.business.sip;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class SipSimulatorBundlePublisher {
    private final Path output;
    private final Properties effective = new Properties();

    public SipSimulatorBundlePublisher(
        @Value("${voglander.external-simulator.bundle-file:}") String output,
        @Value("${voglander.external-simulator.server-host:127.0.0.1}") String host,
        @Value("${sip.server.port:5060}") int port,
        @Value("${sip.client.port:5061}") int commandPort,
        @Value("${sip.server.server-id:${sip.server.serverId:34020000002000000001}}") String server,
        @Value("${voglander.external-simulator.device-id:34020000001320000321}") String device,
        @Value("${sip.server.password:}") String password,
        @Value("${voglander.business-settings.effective-sip-revision:0}") String revision) {
        this.output = output.isBlank() ? null : Path.of(output).toAbsolutePath();
        effective.setProperty("host", host);
        effective.setProperty("port", Integer.toString(port));
        effective.setProperty("commandPort", Integer.toString(commandPort));
        effective.setProperty("serverId", server);
        effective.setProperty("deviceId", device);
        effective.setProperty("password", password.stripTrailing());
        effective.setProperty("revision", revision);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void publish() {
        if (output == null) return;
        Path temp = null;
        try {
            if (effective.getProperty("password").isBlank()) {
                Files.deleteIfExists(output);
                return;
            }
            temp = Files.createTempFile(output.getParent(), "sip-bundle-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (var stream = Files.newOutputStream(temp)) { effective.store(stream, null); }
            Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) {
            throw new IllegalStateException("SIP simulator settings could not be published");
        } finally { if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) {} }
    }
}
