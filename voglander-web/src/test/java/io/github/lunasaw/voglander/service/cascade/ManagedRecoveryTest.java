package io.github.lunasaw.voglander.service.cascade;

import java.util.UUID;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.*;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.*;

class ManagedRecoveryTest {
    private final ManagedCascadeManager store = mock(ManagedCascadeManager.class);
    private final ManagedNode node = mock(ManagedNode.class);
    private final ManagedPeer peer = mock(ManagedPeer.class);
    private final UUID id = UUID.randomUUID();
    private final Leg lower = new Leg(id, LOWER, "b", "a", UUID.randomUUID(), "lower", "a".repeat(64),
        "managed", "b".repeat(32), "managed:" + id);
    private final Leg upper = new Leg(id, UPPER, "a", "b", UUID.randomUUID(), "upper", "c".repeat(64),
        "rtp", "gb_managed_" + "a".repeat(32), null);
    private final Pair pair = new Pair(upper, lower, null);
    private final Entry entry = new Entry(pair, "camera", "EVIDENCE_PENDING", 2);
    private final ManagedRecovery recovery = new ManagedRecovery(store, node, peer, Runnable::run);
    private final UUID epoch = UUID.randomUUID();

    private ManagedPeer.Answer report(String status) {
        return new ManagedPeer.Answer(1, "a", "b", UUID.randomUUID(), pair, null, status, 2, epoch);
    }

    @Test void terminalSamplesCannotSpanMissingPeerOrLiveLowerMedia() {
        when(store.pending(LOWER)).thenReturn(List.of(entry));
        when(peer.proof(pair)).thenReturn(report(TERMINAL)).thenThrow(new IllegalStateException())
            .thenReturn(report(TERMINAL), report(TERMINAL), report(TERMINAL), report(TERMINAL));
        when(node.proof(lower)).thenReturn(TERMINAL, TERMINAL, PRESENT, TERMINAL, TERMINAL);
        for (int i=1; i<=5; i++) { long time = i * 2000000000L; recovery.sweep(() -> time); }
        verify(store, never()).release(any());
        recovery.sweep(() -> 12000000000L);
        verify(store).release(entry);
    }

    @Test void unknownOrActiveUpperNeverStopsOrReleasesLiveLower() {
        when(store.pending(LOWER)).thenReturn(List.of(new Entry(pair, "camera", "MUTATION_POSSIBLE", 1)));
        when(peer.proof(pair)).thenReturn(report(UNKNOWN), report(PRESENT));
        recovery.sweep(() -> 1L);
        recovery.sweep(() -> 2000000000L);
        verify(store, never()).stop(any());
        verify(store, never()).release(any());
        verifyNoInteractions(node);
    }

    @Test void retriesUnconfirmedStopButNeverTreatsItAsAbsence() {
        when(store.pending(LOWER)).thenReturn(List.of(entry));
        when(peer.proof(pair)).thenReturn(report(TERMINAL));
        when(node.proof(lower)).thenReturn(UNKNOWN);
        recovery.sweep(() -> 1L);
        verify(node).stop(lower);
        verify(store, never()).release(any());
    }

    @Test void slowPeerDoesNotBlockAnotherAttemptOrQueueDuplicateWork() {
        var tasks = new java.util.ArrayList<Runnable>();
        var worker = new ManagedRecovery(store, node, peer, tasks::add);
        var other = new Leg(UUID.randomUUID(), LOWER, "b", "a", lower.owner(), "lower", lower.generation(),
            "managed", "c".repeat(32), "other");
        var slow = new Entry(new Pair(upper, other, null), "device", "EVIDENCE_PENDING", 2);
        when(store.pending(LOWER)).thenReturn(List.of(slow, entry));
        when(peer.proof(pair)).thenReturn(report(TERMINAL));
        when(node.proof(lower)).thenReturn(TERMINAL);
        worker.sweep(() -> 1L);
        tasks.get(1).run();
        worker.sweep(() -> 2000000000L);
        org.junit.jupiter.api.Assertions.assertEquals(3, tasks.size());
        tasks.get(2).run();
        verify(store).release(entry);
    }

    @Test void unpairedReceiverRetriesOnlyItsCommittedStopUntilConfirmed() {
        when(store.stoppingReceivers()).thenReturn(List.of(upper));
        when(node.stop(upper)).thenThrow(new IllegalStateException()).thenReturn(UNKNOWN, TERMINAL);
        recovery.sweep(() -> 1L);
        recovery.sweep(() -> 2L);
        verify(store, never()).receiverStopped(any());
        recovery.sweep(() -> 3L);
        verify(store).receiverStopped(upper);
        verifyNoInteractions(peer);
        verify(store, never()).release(any());
    }
}
