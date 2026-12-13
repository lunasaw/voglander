package io.github.lunasaw.voglander.manager.service.impl;

import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SessionRevocationsTest {
    @Test
    void expiredMarkersAreRemovedOnNextLogout() {
        String first = SessionRevocations.add(null, "first", 100, 110);
        assertTrue(SessionRevocations.contains(first, "first"));
        assertFalse(SessionRevocations.contains(first, "other"));
        String second = SessionRevocations.add(first, "second", 110, 120);
        assertFalse(SessionRevocations.contains(second, "first"));
        assertTrue(SessionRevocations.contains(second, "second"));
        assertEquals(second, SessionRevocations.add(second, "second", 112, 122));
    }

    @Test
    void supportsOpaqueLegacyDataAndNeverSilentlyDropsLiveMarkers() {
        String text = "opaque legacy data";
        assertFalse(SessionRevocations.contains(text, "new"));
        String saved = SessionRevocations.add(text, "new", 1, 20);
        assertEquals(text, JSON.parseObject(saved).get("legacyExtend"));
        assertTrue(SessionRevocations.contains(saved, "new"));
        assertThrows(IllegalStateException.class,
            () -> SessionRevocations.add("x".repeat(65_535), "other", 2, 30));
        assertThrows(IllegalStateException.class, () -> SessionRevocations.contains(saved.substring(0, saved.length() - 1), "new"));
    }

    @Test
    void privateStateCannotBeOverwrittenWithAnInvalidMap() {
        var saved = SessionRevocations.add("{\"preexisting\":123}", "one", 10, 20);
        var keys = JSON.parseObject(saved);
        assertEquals(123, keys.get("preexisting"));
        keys.put("revokedSessionsV1", false);
        assertThrows(IllegalStateException.class, () -> SessionRevocations.add(keys.toString(), "two", 10, 20));
        assertThrows(IllegalStateException.class, () -> SessionRevocations.contains(keys.toString(), "one"));
    }
}
