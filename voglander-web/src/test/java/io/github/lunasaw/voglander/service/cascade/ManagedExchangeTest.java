package io.github.lunasaw.voglander.service.cascade;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedNode;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedWire;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedPeer.Query;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSettings;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Entry;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Leg;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Pair;
import org.junit.jupiter.api.Test;

class ManagedExchangeTest {
    private final ManagedSettings settings = ManagedMediaServiceTest.settings(UPPER);
    private final ManagedNode node = mock(ManagedNode.class);
    private final ManagedCascadeManager store = mock(ManagedCascadeManager.class);
    private final ManagedCascadeExchange exchange = new ManagedCascadeExchange(settings, node, store, null);
    private final UUID id = UUID.randomUUID();
    private final Leg upper = new Leg(id, UPPER, "a", "b", UUID.randomUUID(), "node", "a".repeat(64),
        "rtp", "gb_managed_" + "a".repeat(32), null);
    private final Leg lower = new Leg(id, LOWER, "b", "a", UUID.randomUUID(), "lower", "c".repeat(64),
        "managed", "a".repeat(32), "managed:" + id);
    private final Pair pair = new Pair(upper, lower, null);

    private Query fresh() {
        return new Query(1, "b", "a", UUID.randomUUID(), System.currentTimeMillis(), pair);
    }

    @Test void rejectVersionScopeAndReplayBeforeObservingAnyMedia() {
        when(store.find(id, UPPER)).thenReturn(Optional.empty());
        var query = fresh();
        assertThrows(IllegalArgumentException.class, () -> exchange.exchange(id, "proof",
            new Query(2, "b", "a", query.nonce(), query.issuedMs(), pair)));
        assertThrows(IllegalArgumentException.class, () -> exchange.exchange(id, "proof",
            new Query(1, "b", "other", query.nonce(), query.issuedMs(), pair)));
        assertThrows(java.util.NoSuchElementException.class, () -> exchange.exchange(id, "proof", query));
        assertThrows(IllegalArgumentException.class, () -> exchange.exchange(id, "proof", query));
        verify(store).find(id, UPPER);
        verifyNoInteractions(node);
    }

    @Test void restartedUpperCannotAdmitOldOwnerButMayProveDurableStopWithLiveSupervisor() {
        when(store.find(id, UPPER)).thenReturn(Optional.of(new Entry(pair, null, "MUTATION_POSSIBLE", 1)));
        when(node.proof(upper)).thenReturn(PRESENT, PRESENT, TERMINAL);
        assertEquals(UNKNOWN, exchange.exchange(id, "proof", fresh()).status());
        when(store.find(id, UPPER)).thenReturn(Optional.of(new Entry(pair, null, "EVIDENCE_PENDING", 2)));
        assertEquals("STOPPING", exchange.exchange(id, "proof", fresh()).status());
        var query = fresh();
        var answer = exchange.exchange(id, "proof", query);
        assertEquals(TERMINAL, answer.status());
        assertEquals(settings.owner, answer.responderEpoch());
        assertEquals(query.nonce(), answer.nonce());
        assertEquals(pair, answer.pair());
        assertEquals(2, answer.revision());
    }

    @Test void canonicalWireRoundTripsAndRejectsDuplicateUnknownOrMistypedFields() {
        var query = fresh();
        byte[] encoded = ManagedWire.encode(query);
        assertEquals(query, ManagedWire.decode(encoded, Query.class));
        String wire = new String(encoded, StandardCharsets.UTF_8);
        int start = wire.indexOf('"');
        int end = wire.indexOf(',', start);
        String field = wire.substring(start, end + 1);
        for (String changed : new String[]{wire + wire, wire.replace(field, field + field),
                wire.replace("version", "unknown"), wire.replace(":" + query.issuedMs(), ":null")}) {
            assertThrows(IllegalArgumentException.class,
                () -> ManagedWire.decode(changed.getBytes(StandardCharsets.UTF_8), Query.class));
        }
    }
}
