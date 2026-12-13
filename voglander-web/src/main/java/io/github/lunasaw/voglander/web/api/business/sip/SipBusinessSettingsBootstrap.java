package io.github.lunasaw.voglander.web.api.business.sip;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

public class SipBusinessSettingsBootstrap implements EnvironmentPostProcessor, Ordered {
    private static final SecureRandom RANDOM = new SecureRandom();
    @Override public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }

    @Override public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        String file = env.getProperty("voglander.business-settings.sip-file", "${user.home}/.voglander/sip-settings");
        if (file.isBlank()) return;
        Path path = Path.of(env.resolveRequiredPlaceholders(file));
        String existingPassword = env.getProperty("sip.server.password", "");
        int commandPort = env.getProperty("sip.client.port", Integer.class, 5061);
        var stored = SipBusinessSettings.readStored(path);
        if (env.getProperty("voglander.business-settings.bootstrap-sip-password", Boolean.class, false)
            && existingPassword.isBlank() && stored.map(s -> s.sealed().isEmpty()).orElse(true)) {
            String host = env.getProperty("voglander.external-simulator.server-host", "127.0.0.1");
            int port = env.getProperty("sip.server.port", Integer.class, 5060);
            String id = env.getProperty("sip.server.server-id",
                env.getProperty("sip.server.serverId", "34020000002000000001"));
            String device = env.getProperty("voglander.external-simulator.device-id", "34020000001320000321");
            var settings = new SipBusinessSettings(path.toString(), env.getProperty("VOG_JWT_SECRET", ""),
                host, port, id, device, existingPassword, "0", commandPort);
            var current = settings.read();
            byte[] entropy = new byte[24];
            RANDOM.nextBytes(entropy);
            String firstPassword = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
            settings.write(new SipBusinessSettings.Update(current.serverHost(), current.serverPort(),
                current.serverId(), current.deviceId(), current.revision(), firstPassword));
            stored = SipBusinessSettings.readStored(path);
        }
        stored.ifPresent(saved -> {
            SipBusinessSettings.requireSeparatePort(saved.port(), commandPort);
            Map<String, Object> values = new HashMap<>();
            values.put("sip.server.port", saved.port());
            values.put("sip.server.server-id", saved.server());
            values.put("sip.server.serverId", saved.server());
            values.put("voglander.external-simulator.device-id", saved.device());
            // Advertised/bind addresses are deliberately not changed by editing the client route.
            values.put("voglander.external-simulator.server-host", saved.host());
            values.put("voglander.business-settings.effective-sip-revision", saved.revision());
            if (!saved.sealed().isEmpty()) {
                values.put("sip.server.password",
                    SipBusinessSettings.crypt(saved.sealed(), env.getProperty("VOG_JWT_SECRET", ""), false));
            }
            env.getPropertySources().addFirst(new MapPropertySource("approvedGb28181BusinessSettings", values));
        });
    }
}
