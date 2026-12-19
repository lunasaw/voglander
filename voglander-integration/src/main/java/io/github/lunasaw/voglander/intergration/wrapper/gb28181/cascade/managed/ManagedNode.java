package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Invite;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Leg;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Commands and observations use the same TLS-pinned supervisor and its exact child process. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public final class ManagedNode {
    private final ManagedSettings settings;
    private final ManagedTransport transport;
    record Reply(String site, String node, UUID nonce, String generation, String status, int port) {}

    public String generation() {
        var reply = command("identity", null, Map.of());
        if (!"READY".equals(reply.status())) throw new IllegalStateException("Node not ready");
        return reply.generation();
    }

    public int open(Leg leg) {
        return port(command("open", leg, Map.of()));
    }

    public int start(Leg leg, Invite invite, ManagedSource.Input source) {
        return port(command("start", leg, Map.of("address", invite.address(), "port", invite.port(), "ssrc", invite.ssrc(),
            "uri", source.uri().toASCIIString(), "username", source.username(), "password", source.password(),
            "from", source.from() == null ? "" : source.from().toString(),
            "to", source.to() == null ? "" : source.to().toString())));
    }

    public String stop(Leg leg) { return command("stop", leg, Map.of()).status(); }
    public String proof(Leg leg) { return command("proof", leg, Map.of()).status(); }

    private int port(Reply reply) {
        if (!PRESENT.equals(reply.status()) || reply.port() < 1 || reply.port() > 65535) {
            throw new IllegalStateException("Missing managed media port");
        }
        return reply.port();
    }

    private Reply command(String op, Leg leg, Map<String, Object> params) {
        UUID nonce = UUID.randomUUID();
        Map<String, Object> body = new HashMap<>(params);
        body.put("op", op);
        body.put("nonce", nonce);
        body.put("issuedMs", System.currentTimeMillis());
        body.put("site", settings.site);
        body.put("node", settings.node);
        if (leg != null) {
            if (!settings.site.equals(leg.site()) || !settings.node.equals(leg.node()) || !settings.role.equals(leg.role())) {
                throw new IllegalStateException("Managed media owner changed");
            }
            body.put("role", leg.role());
            body.put("generation", leg.generation());
            body.put("attempt", leg.attempt());
            body.put("owner", leg.owner());
            body.put("app", leg.app());
            body.put("stream", leg.stream());
        }
        Reply reply = transport.toNode(body, Reply.class);
        if (!nonce.equals(reply.nonce()) || !settings.site.equals(reply.site()) || !settings.node.equals(reply.node())
            || !reply.generation().matches("[0-9a-f]{64}") || (leg != null && !leg.generation().equals(reply.generation()))) {
            throw new IllegalStateException("Unverified media identity");
        }
        return reply;
    }
}
