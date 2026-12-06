package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CascadeRtpSsrcTest {
    @Test
    void acceptsUnpaddedNativeVoglanderAndStandardSsrcValues() {
        assertTrue(CascadeMediaInviteListener.isRtpSsrc("200007622"));
        assertTrue(CascadeMediaInviteListener.isRtpSsrc("0200007622"));
        assertTrue(CascadeMediaInviteListener.isRtpSsrc("4294967295"));
    }

    @Test
    void rejectsInvalidOrOverflowingValues() {
        assertFalse(CascadeMediaInviteListener.isRtpSsrc(null));
        assertFalse(CascadeMediaInviteListener.isRtpSsrc("0000000000"));
        assertFalse(CascadeMediaInviteListener.isRtpSsrc("-200007622"));
        assertFalse(CascadeMediaInviteListener.isRtpSsrc("4294967296"));
        assertFalse(CascadeMediaInviteListener.isRtpSsrc(" 200007622"));
    }
}
