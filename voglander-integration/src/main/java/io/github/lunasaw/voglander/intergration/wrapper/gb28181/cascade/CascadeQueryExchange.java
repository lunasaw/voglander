package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.query.DeviceConfigDownload;
import io.github.lunasaw.gb28181.common.entity.query.PresetQuery;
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

    private record Pending(String device, String channel, String ip, int port, boolean udp, boolean preset,
                           CompletableFuture<Object> completion) {}

    Object query(String device, String channel, String configType) {
        if (!slots.tryAcquire()) return null;
        String sn = Integer.toString(serial.updateAndGet(value -> value >= 999_999 ? 100_000 : value + 1));
        Pending entry = null;
        try {
            var peer = sessions.getObject().getToDevice(device);
            if (peer == null || !device.equals(peer.getUserId()) || !StringUtils.hasText(peer.getIp())
                || peer.getPort() <= 0 || peer.getPort() > 65535 || !StringUtils.hasText(peer.getTransport())) return null;
            var request = new Pending(device, channel, peer.getIp(), peer.getPort(), "UDP".equalsIgnoreCase(peer.getTransport()),
                configType == null, new CompletableFuture<>());
            if (pending.putIfAbsent(sn, request) != null) return null;
            entry = request;
            Object body;
            if (request.preset()) {
                body = new PresetQuery(sn, channel);
            } else {
                var config = new DeviceConfigDownload("ConfigDownload", sn, channel);
                config.setConfigType(configType);
                body = config;
            }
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
        var request = inbound.get();
        if (request == null || event.getSn() == null) return;
        var entry = pending.get(event.getSn());
        if (entry == null || !entry.device().equals(event.getDeviceId())
            || !entry.device().equals(SipUtils.getUserIdFromFromHeader(request))) return;
        var ip = entry.udp() ? request.getPeerPacketSourceAddress() : request.getRemoteAddress();
        int port = entry.udp() ? request.getPeerPacketSourcePort() : request.getRemotePort();
        if (ip == null || port != entry.port() || !entry.ip().equals(ip.getHostAddress())) return;
        if (entry.preset() && event.getPayload() instanceof PresetQueryResponse reply
            && "PresetQuery".equals(reply.getCmdType()) && event.getSn().equals(reply.getSn())
            && entry.channel().equals(reply.getDeviceId())) entry.completion().complete(reply);
        if (!entry.preset() && event.getPayload() instanceof DeviceConfigDownloadResponse reply
            && "ConfigDownload".equals(reply.getCmdType()) && event.getSn().equals(reply.getSn())
            && entry.channel().equals(reply.getDeviceId())) entry.completion().complete(reply);
    }
}
