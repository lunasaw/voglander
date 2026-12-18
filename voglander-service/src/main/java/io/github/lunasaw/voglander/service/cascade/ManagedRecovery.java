package io.github.lunasaw.voglander.service.cascade;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.util.UUID;
import java.util.function.LongSupplier;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedNode;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedPeer;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Entry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** The authenticated upper's durable stop intent is authoritative even when SIP BYE is lost. */
@Slf4j
@Service
@TechnicalScheduler(category = TechnicalScheduler.Category.PROTOCOL)
@RequiredArgsConstructor
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public class ManagedRecovery {
    private final ManagedCascadeManager store;
    private final ManagedNode node;
    private final ManagedPeer peer;
    private final TerminalSamples samples = new TerminalSamples();
    private record Proof(Entry local, UUID remoteProcess, long remoteRevision) {}

    @Scheduled(fixedDelay = 1500)
    public void reconcile() {
        sweep(System::nanoTime);
    }

    void sweep(LongSupplier clock) {
        for (var entry : store.pending(LOWER)) {
            var id = entry.pair().lower().attempt();
            try {
                observe(entry, clock);
            } catch (RuntimeException unavailable) {
                samples.invalidate(id);
                log.debug("Managed media evidence unavailable; lease retained ({})", unavailable.getClass().getSimpleName());
            }
        }
    }

    private void observe(Entry entry, LongSupplier clock) {
        var pair = entry.pair();
        var lower = pair.lower();
        var id = lower.attempt();
        var remote = peer.proof(pair);
        if (remote.revision() != 2 || remote.responderEpoch() == null
            || !(TERMINAL.equals(remote.status()) || "STOPPING".equals(remote.status()))) {
            samples.invalidate(id);
            return;
        }
        if ("MUTATION_POSSIBLE".equals(entry.phase())) {
            samples.invalidate(id);
            if (store.stop(lower)) node.stop(lower);
            return;
        }
        if (!"EVIDENCE_PENDING".equals(entry.phase()) || entry.revision() != 2) {
            samples.invalidate(id);
            return;
        }
        String local = node.proof(lower);
        if (!TERMINAL.equals(remote.status()) || !TERMINAL.equals(local)) {
            samples.invalidate(id);
            if (PRESENT.equals(local)) node.stop(lower);
            return;
        }
        if (samples.observe(id, new Proof(entry, remote.responderEpoch(), remote.revision()), clock.getAsLong())
            && store.release(entry)) {
            log.info("Managed cascade lease released after two paired terminal proofs");
        }
    }
}
