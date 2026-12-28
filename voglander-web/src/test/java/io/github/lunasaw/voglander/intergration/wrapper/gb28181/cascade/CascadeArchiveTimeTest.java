package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientByeEvent;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CascadeArchiveTimeTest {
    private final Instant actual = Instant.parse("2026-06-01T08:01:00Z");
    private final Instant now = Instant.parse("2026-12-05T00:00:00Z");

    @Test void downloadRetainsFileTypeAndSpeedOnlyForTheSelectedChannel() {
        var offer = new io.github.lunasaw.gb28181.common.entity.sdp.GbSessionDescription(null);
        offer.setSessionType(io.github.lunasaw.gb28181.common.entity.enums.InviteSessionNameEnum.DOWNLOAD);
        offer.setMediaUri("alias:2");
        offer.setDownloadSpeed("4");
        assertEquals(new CascadeLiveSource.ArchiveOptions(2, true, 4),
            CascadeMediaInviteListener.archiveOptions(offer, "alias"));
        assertThrows(IllegalArgumentException.class, () -> CascadeMediaInviteListener.archiveOptions(offer, "other"));
        for (String speed : new String[]{"-1", "0", "2.0", "9999999999", "2/3"}) {
            offer.setDownloadSpeed(speed);
            assertThrows(IllegalArgumentException.class, () -> CascadeMediaInviteListener.archiveOptions(offer, "alias"));
        }
        offer.setDownloadSpeed(null);
        offer.setMediaUri("alias:9");
        assertThrows(IllegalArgumentException.class, () -> CascadeMediaInviteListener.archiveOptions(offer, "alias"));
    }

    @Test void sdkNtpAndUnixCameraTimesMapToIdenticalAbsoluteWindow() {
        long epoch = actual.getEpochSecond(), ntp = epoch+2208988800L;
        var expected = new CascadeArchiveSource.Window(actual, actual.plusSeconds(5));
        assertEquals(expected,CascadeMediaInviteListener.parseArchiveWindow(""+ntp,""+(ntp+5),now));
        assertEquals(expected,CascadeMediaInviteListener.parseArchiveWindow(""+epoch,""+(epoch+5),now));
    }

    @Test void rejectsMixedReversedUnboundedAndFarFutureWindows() {
        long epoch = actual.getEpochSecond(), ntp = epoch+2208988800L;
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+epoch,""+(ntp+5),now));
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+(ntp+5),""+ntp,now));
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow("0","0",now));
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+epoch,""+(epoch+3601),now));
        long future = now.plusSeconds(60).getEpochSecond();
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+future,""+(future+1),now));
    }

    @Test
    @SuppressWarnings("unchecked")
    void closedWorkerExpiresOnlyItsMatchingCallAndLateByeCannotReleaseTwice() {
        var channels = mock(CascadeChannelManager.class);
        var listener = new CascadeMediaInviteListener(channels, mock(VoglanderServerMediaCommand.class));
        var bind = new CascadeChannelDTO();
        bind.setLocalDeviceId("device");
        bind.setLocalChannelId("local");
        bind.setCascadeChannelId("channel");
        when(channels.forwardingTarget(bind)).thenReturn(DeviceAgreementEnum.ONVIF_IPC);
        var sessions = (Map<String, CascadeMediaInviteListener.MediaSession>)
            ReflectionTestUtils.getField(listener, "activeSessions");
        var incoming = (Map<String, CascadeLiveSource.Stream>) ReflectionTestUtils.getField(listener, "incoming");
        var expiry = (Map<String, Long>) ReflectionTestUtils.getField(listener, "archiveExpiry");
        var first = mock(ArchiveControl.class);
        var second = mock(ArchiveControl.class);
        when(first.active()).thenReturn(true);
        when(second.active()).thenReturn(true);
        var owned = Map.of("one", first, "two", second);
        owned.forEach((id, control) -> {
            sessions.put(id, new CascadeMediaInviteListener.MediaSession(id, "device", "channel", false, "peer", "local"));
            incoming.put(id, new CascadeLiveSource.Stream("127.0.0.1", "", "vhost", "archive", id, control));
            expiry.put(id, System.nanoTime() + TimeUnit.HOURS.toNanos(1));
        });
        try (var relay = mockStatic(CascadeRtpRelay.class)) {
            var selected = incoming.get("one");
            assertSame(selected, listener.archiveForControl("one", "peer", bind));
            assertNull(listener.archiveForControl("one", "wrong-peer", bind));
            bind.setLocalChannelId("replaced");
            assertNull(listener.archiveForControl("one", "peer", bind));
            bind.setLocalChannelId("local");
            when(channels.forwardingTarget(bind)).thenReturn(null);
            assertNull(listener.archiveForControl("one", "peer", bind));
            when(channels.forwardingTarget(bind)).thenReturn(DeviceAgreementEnum.ONVIF_IPC);
            when(first.active()).thenReturn(false);
            assertNull(listener.archiveForControl("one", "peer", bind));
            listener.expireAdaptedArchiveCalls();
            listener.onBye(new ClientByeEvent(this, "one", 200));
            verify(first).cancel();
            relay.verify(() -> CascadeRtpRelay.stop(selected, "one"));
            verify(first).run();
            assertNull(sessions.get("one"));
            assertNull(incoming.get("one"));
            assertNull(expiry.get("one"));
            assertSame(incoming.get("two"), listener.archiveForControl("two", "peer", bind));
            verify(second, never()).run();
            expiry.put("two", System.nanoTime() - 1);
            assertNull(listener.archiveForControl("two", "peer", bind));
            listener.expireAdaptedArchiveCalls();
            verify(second).run();
            assertEquals(0, sessions.size());
            assertEquals(0, incoming.size());
        }
    }
}
