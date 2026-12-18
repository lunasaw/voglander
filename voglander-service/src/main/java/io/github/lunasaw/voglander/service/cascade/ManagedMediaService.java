package io.github.lunasaw.voglander.service.cascade;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedProtocol.*;

import java.net.URI;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedInviteGate;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedNode;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedPeer;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSettings;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSignaling;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSource;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Invite;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Leg;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Pair;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishContext;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
public final class ManagedMediaService implements ManagedInviteGate {
    private final ManagedSettings settings;
    private final ManagedCascadeManager store;
    private final ManagedSignaling signaling;
    private final ManagedPeer peer;
    private final ManagedNode node;
    private final ManagedSource sources;
    private final RegionalMediaAdmissions regional;

    public boolean sends(String device, String channel) { return settings.sends(device, channel); }
    @Override public boolean receives(String platform, String channel) { return settings.receives(platform, channel); }

    public MediaEstablishResult establish(MediaEstablishContext ctx, String ip, BooleanSupplier emptyReceiver) {
        if (!sends(ctx.getDeviceId(), ctx.getChannelId()) || !settings.node.equals(ctx.getNode().getServerId())
            || (ctx.getStreamMode() != null && !"UDP".equalsIgnoreCase(ctx.getStreamMode()))) {
            return MediaEstablishResult.failure("受管级联节点或传输模式不匹配");
        }
        UUID id = UUID.randomUUID();
        var lower = peer.register(id);
        var upper = new Leg(id, UPPER, settings.site, settings.peer, settings.owner, settings.node,
            node.generation(), "rtp", ctx.getStreamId(), null);
        store.stageUpper(upper);
        if (!store.start(upper)) throw new IllegalStateException("Managed receiver slot is unavailable");
        try {
            int port = node.open(upper);
            if (ctx.getRtpPortOpened() != null) ctx.getRtpPortOpened().accept(port);
            if (!emptyReceiver.getAsBoolean()) throw new IllegalStateException("Receiver is not empty");
            var offer = signaling.prepare(ctx.getChannelId(), ip, port, ctx.getPlaybackStart(), ctx.getPlaybackEnd());
            var pair = new Pair(upper, lower, offer.invite());
            store.pairUpper(pair);
            peer.prepare(pair);
            if (ctx.getInviteRequested() != null) ctx.getInviteRequested().run();
            offer.send().run();
            return MediaEstablishResult.success(offer.invite().callId(), ip, port);
        } catch (RuntimeException failure) {
            stopSafely(upper);
            log.warn("Managed receiver unavailable ({})", failure.getClass().getSimpleName());
            return MediaEstablishResult.failure("受管级联请求未完成");
        }
    }

    @Override
    public Relay receive(Invite actual, CascadeChannelDTO channel, Instant from, Instant to) {
        if (!receives(channel.getPlatformId(), channel.getCascadeChannelId())) {
            throw new IllegalStateException("Unexpected channel");
        }
        var pair = store.ticket(actual);
        var leg = pair.lower();
        if (!actual.equals(pair.invite()) || !settings.owner.equals(leg.owner()) || !settings.node.equals(leg.node())
            || !node.generation().equals(leg.generation())) throw new IllegalStateException("Stale lower binding");
        var proof = peer.proof(pair);
        if (!PRESENT.equals(proof.status()) || proof.revision() != 1
            || !pair.upper().owner().equals(proof.responderEpoch())) throw new IllegalStateException("Unverified receiver");
        var media = regional.registeredNode(leg.node());
        String host = media.getHost();
        String address = URI.create(host.contains("://") ? host : "http://" + host).getHost();
        if (address == null) throw new IllegalStateException("Missing media address");
        // Read-only ONVIF discovery can reject an offline camera or an uncovered recording window.
        // Resolve it before pinning. The transaction checks the ticket again after these network reads.
        var source = sources.resolve(channel, from, to);
        store.admit(pair, channel.getLocalDeviceId());
        if (!store.start(leg)) throw new IllegalStateException("Managed sender slot is unavailable");
        try {
            return new Relay(address, node.start(leg, actual, source));
        } catch (RuntimeException failure) {
            stopSafely(leg);
            throw failure;
        }
    }

    public Optional<Boolean> closeReceiver(String stream) {
        return store.upperByStream(stream).map(this::stopSafely);
    }

    private boolean stopSafely(Leg leg) {
        try {
            if (!store.stop(leg) || !TERMINAL.equals(node.stop(leg))) return false;
            if (UPPER.equals(leg.role())) store.receiverStopped(leg);
            return true;
        } catch (RuntimeException failure) {
            log.warn("Managed media termination unconfirmed ({})", failure.getClass().getSimpleName());
            return false;
        }
    }
}
