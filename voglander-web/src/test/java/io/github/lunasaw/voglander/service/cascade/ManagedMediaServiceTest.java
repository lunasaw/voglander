package io.github.lunasaw.voglander.service.cascade;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.*;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.*;
import io.github.lunasaw.zlm.config.ZlmNode;

class ManagedMediaServiceTest {
    private static final String PLATFORM = "34020000002000000001";
    private static final String DEVICE = "34020000002000000002";
    private static final String CHANNEL = "34020000001320000001";
    private final ManagedCascadeManager store = mock(ManagedCascadeManager.class);
    private final ManagedNode node = mock(ManagedNode.class);
    private final ManagedPeer peer = mock(ManagedPeer.class);
    private final ManagedSource sources = mock(ManagedSource.class);
    private final RegionalMediaAdmissions regional = mock(RegionalMediaAdmissions.class);
    private final ManagedSettings settings = settings(LOWER);
    private final ManagedMediaService service = new ManagedMediaService(settings, store, null, peer, node, sources, regional);
    private final CascadeChannelDTO channel = new CascadeChannelDTO();
    private final UUID id = UUID.randomUUID();
    private final Leg lower = new Leg(id, LOWER, "b", "a", settings.owner, "node", "a".repeat(64),
        "managed", id.toString().replace("-", ""), "managed:" + id);
    private final Leg upper = new Leg(id, UPPER, "a", "b", UUID.randomUUID(), "upper", "c".repeat(64),
        "rtp", "gb_managed_" + "a".repeat(32), null);
    private final Invite invite = new Invite("call", "tag", PLATFORM, CHANNEL, "127.0.0.1", 7000, "0123456789", "d".repeat(64));
    private final Pair pair = new Pair(upper, lower, invite);

    static ManagedSettings settings(String role) {
        String peer = "voglander.cascade.managed-peer.";
        return new ManagedSettings(new MockEnvironment()
            .withProperty(peer + "enabled", "true").withProperty(peer + "local-role", role)
            .withProperty(peer + "local-site", LOWER.equals(role) ? "b" : "a")
            .withProperty(peer + "peer-site", LOWER.equals(role) ? "a" : "b")
            .withProperty(peer + "peer-cert-sha256", "0".repeat(64))
            .withProperty(PREFIX + "platform-id", PLATFORM).withProperty(PREFIX + "device-id", DEVICE)
            .withProperty(PREFIX + "channels", CHANNEL).withProperty(PREFIX + "node-id", "node"));
    }

    @BeforeEach void bind() {
        channel.setPlatformId(PLATFORM);
        channel.setCascadeChannelId(CHANNEL);
        channel.setLocalDeviceId("camera");
        when(store.ticket(invite)).thenReturn(pair);
        when(node.generation()).thenReturn(lower.generation());
        when(peer.proof(pair)).thenReturn(new ManagedPeer.Answer(1, "a", "b", UUID.randomUUID(), pair, null, PRESENT, 1, upper.owner()));
        var media = mock(ZlmNode.class);
        when(regional.registeredNode("node")).thenReturn(media);
        when(media.getHost()).thenReturn("https://127.0.0.1:8443");
    }

    @Test void onlyExactConfiguredRoleAndChannelOptIn() {
        assertTrue(service.receives(PLATFORM, CHANNEL));
        assertFalse(service.receives(DEVICE, CHANNEL));
        assertFalse(service.receives(PLATFORM, DEVICE));
        assertFalse(service.sends(DEVICE, CHANNEL));
        var sender = settings(UPPER);
        assertTrue(sender.sends(DEVICE, CHANNEL));
        assertFalse(sender.sends(PLATFORM, CHANNEL));
        assertFalse(sender.receives(PLATFORM, CHANNEL));
    }

    @Test void failedSourceLookupNeverPinsCapacityOrStartsMedia() {
        when(sources.resolve(channel, null, null)).thenThrow(new IllegalStateException());
        assertThrows(IllegalStateException.class, () -> service.receive(invite, channel, null, null));
        verify(store, never()).admit(any(), any());
        verify(node, never()).start(any(), any(), any());
    }

    @Test void nodeChangeAndUnverifiedUpperAreRejectedBeforeCameraAccess() {
        when(node.generation()).thenReturn("f".repeat(64), lower.generation());
        when(peer.proof(pair)).thenReturn(new ManagedPeer.Answer(1, "a", "b", UUID.randomUUID(), pair, null, PRESENT, 1, UUID.randomUUID()));
        assertThrows(IllegalStateException.class, () -> service.receive(invite, channel, null, null));
        assertThrows(IllegalStateException.class, () -> service.receive(invite, channel, null, null));
        verifyNoInteractions(sources, regional);
        verify(store, never()).admit(any(), any());
        verify(node, never()).start(any(), any(), any());
    }

    @Test void onlyCommittedBindingCanStartAndReplayCannotStartAgain() {
        var input = new ManagedSource.Input(URI.create("rtsp://127.0.0.1/source"), "", "", null, null);
        when(sources.resolve(channel, null, null)).thenReturn(input);
        when(store.start(lower)).thenReturn(true);
        when(node.start(lower, invite, input)).thenReturn(7001);
        doNothing().doThrow(new IllegalStateException()).when(store).admit(pair, "camera");
        assertEquals(7001, service.receive(invite, channel, null, null).port());
        assertThrows(IllegalStateException.class, () -> service.receive(invite, channel, null, null));
        var order = inOrder(store, node, peer);
        order.verify(store).ticket(invite);
        order.verify(node).generation();
        order.verify(peer).proof(pair);
        order.verify(store).admit(pair, "camera");
        order.verify(store).start(lower);
        order.verify(node).start(lower, invite, input);
        verify(node).start(any(), any(), any());
    }

    @Test void unpairedReceiverStillRequiresItsOwnSupervisor() {
        when(store.upperByStream(upper.stream())).thenReturn(Optional.of(upper));
        when(store.stop(upper)).thenReturn(true);
        when(node.stop(upper)).thenThrow(new IllegalStateException());
        assertEquals(Optional.of(false), service.closeReceiver(upper.stream()));
        assertEquals(Optional.empty(), service.closeReceiver("ordinary"));
    }
}
