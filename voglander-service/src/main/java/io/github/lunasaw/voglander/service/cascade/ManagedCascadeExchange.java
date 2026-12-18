package io.github.lunasaw.voglander.service.cascade;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.util.UUID;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedNode;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedPeer.Answer;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedPeer.Query;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSettings;
import io.github.lunasaw.voglander.manager.manager.CascadePeerOfferManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Leg;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Internal calls are scoped to one configured pair. Never resolve a destination from a proof. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public final class ManagedCascadeExchange {
    private final ManagedSettings settings;
    private final ManagedNode node;
    private final ManagedCascadeManager store;
    private final CascadePeerOfferManager offers;
    private final Challenges challenges = new Challenges();

    public Answer exchange(UUID id, String action, Query q) {
        if (q.version() != 1 || !settings.peer.equals(q.sender()) || !settings.site.equals(q.audience())
            || !challenges.accept(q.nonce(), q.issuedMs(), System.currentTimeMillis())) {
            throw new IllegalArgumentException("Invalid managed challenge");
        }
        if ("identity".equals(action) && LOWER.equals(settings.role) && q.pair() == null) {
            var peer = CascadePeerOfferManager.Peer.forLocalRole(settings.site, settings.peer, settings.role);
            if (!offers.registered(peer, id)) throw new IllegalArgumentException("Missing peer registration");
            return answer(q, identity(id), "READY", 0);
        }
        var pair = q.pair();
        if (pair == null || !id.equals(pair.upper().attempt()) || !id.equals(pair.lower().attempt())) {
            throw new IllegalArgumentException("Invalid pair");
        }
        if ("prepare".equals(action) && settings.receives(pair.invite().platformId(), pair.invite().channel())
            && identity(id).equals(pair.lower()) && pair.upper().stream().matches("gb_managed_[0-9a-f]{32}")
            && pair.upper().generation().matches("[0-9a-f]{64}")) {
            store.prepare(pair);
            return answer(q, null, "PREPARED", 0);
        }
        if ("proof".equals(action) && UPPER.equals(settings.role)) {
            var record = store.find(id, UPPER).filter(row -> row.pair().equals(pair)).orElseThrow();
            String observed = node.proof(pair.upper());
            if ("EVIDENCE_PENDING".equals(record.phase())) {
                if (PRESENT.equals(observed)) observed = "STOPPING";
            } else if (!"MUTATION_POSSIBLE".equals(record.phase()) || !PRESENT.equals(observed)
                || !settings.owner.equals(pair.upper().owner())) {
                observed = UNKNOWN;
            }
            return answer(q, null, observed, record.revision());
        }
        throw new IllegalArgumentException("Unexpected operation for this peer");
    }

    private Leg identity(UUID id) {
        return new Leg(id, LOWER, settings.site, settings.peer, settings.owner, settings.node, node.generation(),
            "managed", id.toString().replace("-", ""), "managed:" + id);
    }

    private Answer answer(Query q, Leg identity, String status, long revision) {
        return new Answer(1, settings.site, settings.peer, q.nonce(), q.pair(), identity, status, revision, settings.owner);
    }
}
