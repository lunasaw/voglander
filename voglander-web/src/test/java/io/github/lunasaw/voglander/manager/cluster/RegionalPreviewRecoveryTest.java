package io.github.lunasaw.voglander.manager.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore.Allocation;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RegionalPreviewRecoveryTest {
    private static final String STREAM = "0123456789abcdef0123456789abcdef";
    private final AtomicLong now = new AtomicLong(55_000);
    private final RegionalMediaStore store = mock(RegionalMediaStore.class);
    private final RegionalMediaHealth health = mock(RegionalMediaHealth.class);
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final MediaNodeDTO node = new MediaNodeDTO();
    private final Allocation row = new Allocation("onvif:" + STREAM, "onvif-lab", "test-zlm", "east",
        "ONVIF_PULL", "LOCAL", Instant.EPOCH);
    private final RegionalPreviewRecovery recovery = new RegionalPreviewRecovery(store, nodes, health, now::get);

    @BeforeEach void available() {
        when(store.read()).thenReturn(Optional.of(new RegionalMediaTopology(1, true, Map.of(), Map.of(),
            Map.of("test-zlm", new RegionalMediaTopology.NodePolicy("east", 1, false, Set.of(Operation.ONVIF_PULL))))));
        when(store.manualPreviewsBefore(anyLong(), anyString(), anyInt())).thenReturn(List.of(row));
        node.setServerId("test-zlm");
        node.setHost("http://127.0.0.1:1");
        node.setSecret("synthetic-test-only");
        node.setEnabled(true);
        when(nodes.getDTOByServerId("test-zlm")).thenReturn(node);
        when(health.health(node)).thenReturn(Health.READY);
        when(health.previewStreams(node)).thenReturn(Optional.of(Set.of()));
    }

    @Test void requiresTwoSeparateConfirmedNegativeObservations() {
        recovery.recover();
        verify(store, never()).releaseAbsentManualPreview(any());
        tick();
        verify(store).releaseAbsentManualPreview(row);
    }

    @Test void confirmsAbsenceOnTheFollowingPassEvenWhenTheLeaseInventorySpansManyPages() {
        var leases = new ArrayList<>(IntStream.range(0, 80).mapToObj(i ->
            new Allocation("onvif:" + String.format("%032x", i), "onvif-lab", "test-zlm", "east",
                "ONVIF_PULL", "LOCAL", Instant.EPOCH)).toList());
        var active = leases.get(leases.size() - 1);
        when(health.previewStreams(node)).thenReturn(Optional.of(Set.of(active.leaseId().substring("onvif:".length()))));
        when(store.manualPreviewsBefore(anyLong(), anyString(), anyInt())).thenAnswer(call -> {
            String after = call.getArgument(1);
            int limit = call.getArgument(2);
            return leases.stream().filter(lease -> lease.leaseId().compareTo(after) > 0).limit(limit).toList();
        });
        when(store.releaseAbsentManualPreview(any())).thenAnswer(call -> leases.remove((Allocation) call.getArgument(0)));

        recovery.recover();
        assertEquals(80, leases.size(), "one inventory observation cannot reclaim any lease");
        tick();
        assertEquals(72, leases.size(), "follow-up observations cannot wait for a complete cursor wrap");
        verify(health, times(2)).previewStreams(node);
        for (int i = 0; i < 20; ++i) tick();
        assertEquals(List.of(active), leases, "reclaim every orphan without releasing the visible source");
    }

    @Test void retainsPlayingAndReconnectingStreamsReportedInEitherRegistry() {
        when(health.previewStreams(node)).thenReturn(Optional.of(Set.of(STREAM)));
        recovery.recover();
        tick();
        verify(store, never()).releaseAbsentManualPreview(any());
    }

    @Test void anUnknownRegistryBreaksNegativeEvidence() {
        recovery.recover();
        when(health.previewStreams(node)).thenReturn(Optional.empty());
        tick();
        when(health.previewStreams(node)).thenReturn(Optional.of(Set.of()));
        tick();
        verify(store, never()).releaseAbsentManualPreview(any());
        tick();
        verify(store).releaseAbsentManualPreview(row);
    }

    @Test void neverCombinesObservationsFromDifferentMediaEndpoints() {
        recovery.recover();
        node.setHost("http://127.0.0.1:2");
        tick();
        verify(store, never()).releaseAbsentManualPreview(any());
        tick();
        verify(store).releaseAbsentManualPreview(row);
    }

    private void tick() {
        now.addAndGet(12_000);
        recovery.recover();
    }
}
