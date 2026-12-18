package io.github.lunasaw.voglander.service.cascade;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedNode;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedPeer;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Entry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** The authenticated upper's durable stop intent is authoritative even when SIP BYE is lost. */
@Slf4j
@Service
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public class ManagedRecovery {
    private final ManagedCascadeManager store;
    private final ManagedNode node;
    private final ManagedPeer peer;
    private final TerminalSamples samples = new TerminalSamples();
    private record Proof(Entry local, UUID remoteProcess, long remoteRevision) {}

    private final Executor executor;
    private final Set<UUID> running = ConcurrentHashMap.newKeySet();
    private final LinkedHashMap<UUID, Runnable> waiting = new LinkedHashMap<>();

    public ManagedRecovery(ManagedCascadeManager store, ManagedNode node, ManagedPeer peer,
                           @Qualifier("threadPoolTaskExecutor") Executor executor) {
        this.store = store;
        this.node = node;
        this.peer = peer;
        this.executor = executor;
    }

    public void reconcile() {
        sweep(System::nanoTime);
    }

    /** Fair, bounded work on the application executor. A slow peer must not block SIP or session GC. */
    synchronized void sweep(LongSupplier clock) {
        var current = new LinkedHashMap<UUID, Runnable>();
        for (var receiver : store.stoppingReceivers()) {
            current.put(receiver.attempt(), () -> {
                if (TERMINAL.equals(node.stop(receiver))) store.receiverStopped(receiver);
            });
        }
        for (var entry : store.pending(LOWER)) {
            current.put(entry.pair().lower().attempt(), () -> observe(entry, clock));
        }
        waiting.keySet().retainAll(current.keySet());
        current.forEach((id, task) -> {
            if (!running.contains(id)) waiting.put(id, task);
        });
        var next = waiting.entrySet().iterator();
        while (running.size() < 8 && next.hasNext()) {
            var item = next.next();
            UUID id = item.getKey();
            var work = item.getValue();
            next.remove();
            running.add(id);
            try {
                executor.execute(() -> {
                    try {
                        work.run();
                    } catch (RuntimeException unavailable) {
                        samples.invalidate(id);
                        log.debug("Managed media evidence unavailable, retaining lease ({})", unavailable.getClass().getSimpleName());
                    } finally {
                        running.remove(id);
                    }
                });
            } catch (RuntimeException rejected) {
                running.remove(id);
                samples.invalidate(id);
                throw rejected;
            }
        }
    }

    private void observe(Entry entry, LongSupplier clock) {
        var pair = entry.pair();
        var lower = pair.lower();
        var id = lower.attempt();
        long started = clock.getAsLong();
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
            if (!TERMINAL.equals(local)) node.stop(lower);
            return;
        }
        if (samples.observe(id, new Proof(entry, remote.responderEpoch(), remote.revision()), started, clock.getAsLong())
            && store.release(entry)) {
            log.info("Managed cascade lease released after two paired terminal proofs");
        }
    }
}
