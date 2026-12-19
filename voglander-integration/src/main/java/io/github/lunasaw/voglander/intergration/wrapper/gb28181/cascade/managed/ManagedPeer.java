package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Leg;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Pair;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public final class ManagedPeer {
    private final ManagedSettings settings;
    private final ManagedTransport transport;
    public record Query(int version, String sender, String audience, UUID nonce, long issuedMs, Pair pair) {}
    public record Answer(int version, String sender, String audience, UUID nonce, Pair pair, Leg identity,
                         String status, long revision, UUID responderEpoch) {}
    private record Registration(String registration) {}

    public Leg register(UUID id) {
        var registered = transport.toPeer(ROOT + id, Map.of("site", settings.site, "role", UPPER,
            "peerOwnerEpoch", settings.owner), Registration.class);
        if (!"REGISTERED".equals(registered.registration())) throw new IllegalStateException("No peer offer");
        var answer = request(id, "identity", null);
        var leg = answer.identity();
        if (!"READY".equals(answer.status()) || !id.equals(leg.attempt()) || !LOWER.equals(leg.role())
            || !settings.peer.equals(leg.site()) || !settings.site.equals(leg.peer()) || !"managed".equals(leg.app())
            || !leg.generation().matches("[0-9a-f]{64}") || !id.toString().replace("-", "").equals(leg.stream())
            || !leg.owner().equals(answer.responderEpoch())
            || !("managed:" + id).equals(leg.lease())) throw new IllegalStateException("Unverified lower site");
        return leg;
    }

    public void prepare(Pair pair) {
        if (!"PREPARED".equals(request(pair.upper().attempt(), "prepare", pair).status())) {
            throw new IllegalStateException("No initial INVITE ticket");
        }
    }

    public Answer proof(Pair pair) {
        return request(pair.upper().attempt(), "proof", pair);
    }

    private Answer request(UUID id, String action, Pair pair) {
        Query query = new Query(1, settings.site, settings.peer, UUID.randomUUID(), System.currentTimeMillis(), pair);
        Answer answer = transport.toPeer(ROOT + id + "/" + action, query, Answer.class);
        if (answer.version() != 1 || !query.nonce().equals(answer.nonce()) || !settings.peer.equals(answer.sender())
            || !settings.site.equals(answer.audience()) || !Objects.equals(pair, answer.pair())) {
            throw new IllegalStateException("Unverified peer response");
        }
        return answer;
    }
}
