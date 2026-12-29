package io.github.lunasaw.voglander.client.vision;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageAccessGrantTest {
    private static final Instant EXPIRY = Instant.parse("2026-12-29T08:00:00Z");
    private static final String TOKEN = "fixture_token_123456";

    @Test
    void expiresAtTheExactInstantOnTheSuppliedClock() {
        ImageAccessGrant grant = new ImageAccessGrant("img_1", TOKEN, EXPIRY, 1);
        assertTrue(grant.isValid(Clock.fixed(EXPIRY.minusNanos(1), ZoneOffset.UTC)));
        assertFalse(grant.isValid(Clock.fixed(EXPIRY, ZoneOffset.UTC)));
        assertFalse(grant.isValid(Clock.fixed(EXPIRY.plusNanos(1), ZoneOffset.UTC)));
        assertThrows(NullPointerException.class, () -> grant.isValid(null));
        assertFalse(grant.toString().contains(TOKEN));
    }

    @Test
    void rejectsPathsUrlsAndMissingOwnership() {
        for (String ref : new String[] {"/tmp/frame", "../frame", "https://invalid/frame", ""}) {
            assertThrows(IllegalArgumentException.class, () -> new ImageAccessGrant(ref, TOKEN, EXPIRY, 1));
        }
        assertThrows(IllegalArgumentException.class, () -> new ImageAccessGrant("img_1", TOKEN, EXPIRY, 0));
    }
}
