package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify;
import io.github.lunasaw.gb28181.common.entity.xml.XmlBean;
import io.github.lunasaw.gb28181.common.entity.response.HomePositionResponse;
import io.github.lunasaw.gb28181.common.entity.response.CruiseTrackListResponse;
import io.github.lunasaw.gb28181.common.entity.response.CruiseTrackResponse;
import io.github.lunasaw.gb28181.common.entity.response.SDCardStatusResponse;
import io.github.lunasaw.gb28181.common.entity.response.PTZPositionResponse;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerNotifyEvent;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigDownloadResponse;
import io.github.lunasaw.gb28181.common.entity.response.PresetQueryResponse;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerQueryResponseEvent;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sip.common.utils.SipUtils;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.util.StringUtils;

/** Bounded channel queries using the same server MESSAGE strategy as CascadeChannelGuard. */
@Slf4j
@RequiredArgsConstructor
class CascadeQueryExchange {
    private final ObjectProvider<DeviceSessionCache> sessions;
    private final ObjectProvider<CommandStrategyFactory> strategies;
    private final ObjectProvider<ServerDeviceSupplier> supplier;
    private final Semaphore slots = new Semaphore(16);
    private final AtomicInteger serial = new AtomicInteger(ThreadLocalRandom.current().nextInt(100_000, 999_999));
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();
    private final ThreadLocal<SIPRequest> inbound = new ThreadLocal<>();

    enum Kind {
        PRESETS("PresetQuery"), CONFIG("ConfigDownload"), PTZ("PTZPosition"), MOBILE("MobilePosition"),
        HOME("HomePositionQuery"), TRACKS("CruiseTrackListQuery"), TRACK("CruiseTrackQuery"), CARD("SDCardStatus");

        final String command;

        Kind(String command) {
            this.command = command;
        }
    }

    @FunctionalInterface
    interface Body {
        XmlBean create(String sn, String channel);
    }

    private record Pending(String device, String channel, String ip, int port, boolean udp, Kind kind,
                           CompletableFuture<Object> completion) {}

    Object query(String device, String channel, Kind kind, Body message) {
        if (!slots.tryAcquire()) return null;
        String sn = Integer.toString(serial.updateAndGet(value -> value >= 999_999 ? 100_000 : value + 1));
        Pending entry = null;
        try {
            var peer = sessions.getObject().getToDevice(device);
            if (peer == null || !device.equals(peer.getUserId()) || !StringUtils.hasText(peer.getIp())
                || peer.getPort() <= 0 || peer.getPort() > 65535 || !StringUtils.hasText(peer.getTransport())) return null;
            var request = new Pending(device, channel, peer.getIp(), peer.getPort(), "UDP".equalsIgnoreCase(peer.getTransport()),
                kind, new CompletableFuture<>());
            if (pending.putIfAbsent(sn, request) != null) return null;
            entry = request;
            var body = message.create(sn, channel);
            var command = CommandContext.builder().role("server").commandType("MESSAGE")
                .fromDevice(supplier.getObject().getServerFromDevice()).toDevice(peer).body(body).build();
            String call = strategies.getObject().getStrategy("server", "MESSAGE").execute(command);
            if (!StringUtils.hasText(call)) return null;
            return request.completion().get(4, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception failure) {
            log.warn("级联通道查询无有效应答: {}", failure.getClass().getSimpleName());
            return null;
        } finally {
            if (entry != null) pending.remove(sn, entry);
            slots.release();
        }
    }

    // Preserve the SDK's own preCheck and XML parsing. Its synchronous event drops the packet source.
    Object receive(SIPRequest request, MethodInvocation call) throws Throwable {
        var previous = inbound.get();
        inbound.set(request);
        try {
            return call.proceed();
        } finally {
            if (previous == null) inbound.remove();
            else inbound.set(previous);
        }
    }

    @EventListener
    public void onReply(ServerQueryResponseEvent event) {
        var entry = matching(event.getSn());
        if (entry == null || !entry.device().equals(event.getDeviceId())) return;
        Object payload = event.getPayload();
        boolean matched = switch (entry.kind()) {
            case PRESETS -> payload instanceof PresetQueryResponse reply
                && matches(entry, event, reply.getCmdType(), reply.getSn(), reply.getDeviceId());
            case CONFIG -> payload instanceof DeviceConfigDownloadResponse reply
                && matches(entry, event, reply.getCmdType(), reply.getSn(), reply.getDeviceId());
            case PTZ -> payload instanceof PTZPositionResponse reply
                && matches(entry, event, reply.getCmdType(), reply.getSn(), reply.getDeviceId());
            case HOME -> payload instanceof HomePositionResponse reply
                && matches(entry, event, reply.getCmdType(), reply.getSn(), reply.getDeviceId());
            case TRACKS -> payload instanceof CruiseTrackListResponse reply
                && matches(entry, event, reply.getCmdType(), reply.getSn(), reply.getDeviceId());
            case TRACK -> payload instanceof CruiseTrackResponse reply
                && matches(entry, event, reply.getCmdType(), reply.getSn(), reply.getDeviceId());
            case CARD -> payload instanceof SDCardStatusResponse reply
                && matches(entry, event, reply.getCmdType(), reply.getSn(), reply.getDeviceId());
            case MOBILE -> false; // MobilePosition is a Notify.
        };
        if (matched) entry.completion().complete(payload);
    }

    private boolean matches(Pending entry, ServerQueryResponseEvent event, String command, String sn, String channel) {
        return entry.kind().command.equals(command) && event.getSn().equals(sn) && entry.channel().equals(channel);
    }

    @EventListener
    public void onPosition(ServerNotifyEvent event) {
        if (!(event.getPayload() instanceof MobilePositionNotify reply)) return;
        var entry = matching(reply.getSn());
        if (entry != null && entry.kind() == Kind.MOBILE && "MobilePosition".equals(reply.getCmdType())
            && entry.channel().equals(reply.getDeviceId()) && entry.channel().equals(event.getDeviceId())) {
            entry.completion().complete(reply);
        }
    }

    private Pending matching(String sn) {
        var request = inbound.get();
        if (request == null || sn == null) return null;
        var entry = pending.get(sn);
        if (entry == null || !entry.device().equals(SipUtils.getUserIdFromFromHeader(request))) return null;
        var ip = entry.udp() ? request.getPeerPacketSourceAddress() : request.getRemoteAddress();
        int port = entry.udp() ? request.getPeerPacketSourcePort() : request.getRemotePort();
        return ip != null && port == entry.port() && entry.ip().equals(ip.getHostAddress()) ? entry : null;
    }
}
