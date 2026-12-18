package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public final class ManagedSettings {
    private static final String PEER = "voglander.cascade.managed-peer.";
    public final String site;
    public final String peer;
    public final String role;
    public final String platform;
    public final String device;
    public final String node;
    public final String peerPin;
    public final Set<String> channels;
    public final UUID owner = UUID.randomUUID();

    public ManagedSettings(Environment env) {
        site = env.getRequiredProperty(PEER + "local-site");
        peer = env.getRequiredProperty(PEER + "peer-site");
        role = env.getRequiredProperty(PEER + "local-role");
        peerPin = env.getRequiredProperty(PEER + "peer-cert-sha256");
        platform = env.getRequiredProperty(PREFIX + "platform-id");
        device = env.getRequiredProperty(PREFIX + "device-id");
        node = env.getRequiredProperty(PREFIX + "node-id");
        channels = Set.of(env.getRequiredProperty(PREFIX + "channels").split(",", -1));
        if (!Boolean.TRUE.equals(env.getProperty(PEER + "enabled", Boolean.class))
            || !Set.of(UPPER, LOWER).contains(role) || !node.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
            || !platform.matches("[0-9]{20}") || !device.matches("[0-9]{20}")
            || channels.stream().anyMatch(id -> !id.matches("[0-9]{20}"))) {
            throw new IllegalArgumentException("Managed media requires explicit peer and channel mappings");
        }
    }

    public boolean sends(String deviceId, String channel) {
        return UPPER.equals(role) && device.equals(deviceId) && channel != null && channels.contains(channel);
    }

    public boolean receives(String platformId, String channel) {
        return LOWER.equals(role) && platform.equals(platformId) && channel != null && channels.contains(channel);
    }
}
