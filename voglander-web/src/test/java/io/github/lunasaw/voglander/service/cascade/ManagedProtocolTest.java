package io.github.lunasaw.voglander.service.cascade;

import static org.junit.jupiter.api.Assertions.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol;

class ManagedProtocolTest {
    @Test void challengesAreSingleUseAndTimeBound() {
        var guard = new ManagedProtocol.Challenges();
        long now = System.currentTimeMillis();
        UUID id = UUID.randomUUID();
        assertTrue(guard.accept(id, now, now));
        assertFalse(guard.accept(id, now, now + 1));
        assertFalse(guard.accept(UUID.randomUUID(), now - 60000, now));
        assertFalse(guard.accept(UUID.randomUUID(), Long.MIN_VALUE, now));
        assertFalse(guard.accept(UUID.randomUUID(), now + 60000, now));
    }

    @Test void clockRollbackCannotReviveAnEvictedChallenge() {
        var guard = new ManagedProtocol.Challenges();
        var id = UUID.randomUUID();
        assertTrue(guard.accept(id, 100000, 100000));
        assertTrue(guard.accept(UUID.randomUUID(), 120000, 120000));
        assertFalse(guard.accept(id, 100000, 100000));
    }

    @Test void endpointsMustBeExplicitHttpsOrigins() {
        assertEquals("https://127.0.0.1:8443", ManagedProtocol.origin("https://127.0.0.1:8443").toString());
        for (String url : new String[]{"http://localhost", "https://a:b@localhost", "https://localhost/path",
                "https://localhost?peer=x", "https://localhost#other", "https:relative"}) {
            assertThrows(IllegalArgumentException.class, () -> ManagedProtocol.origin(url));
        }
    }
}
