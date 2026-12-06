package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlGuard;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Channel-scoped Guard waits for the standardized result, not a SIP acknowledgement. */
@Component
@RequiredArgsConstructor
public class CascadeChannelGuard {
    public enum Outcome { EXECUTED, REJECTED, UNCONFIRMED, UNAVAILABLE }
    private final ObjectProvider<DeviceSessionCache> sessions;
    private final ObjectProvider<CommandStrategyFactory> strategies;
    private final ServerDeviceSupplier supplier;
    private final DeviceChannelManager channels;
    private final Semaphore slots = new Semaphore(16);
    private final ConcurrentHashMap<Key, Pending> waiting = new ConcurrentHashMap<>();

    private record Key(String device, String alias, String sn) {}
    private record Pending(String ip, int port, CompletableFuture<Outcome> result) {}

    public Outcome send(String device, String alias, boolean armed) {
        if (channels.getDtoByDeviceId(device, alias) == null || !slots.tryAcquire()) return Outcome.UNAVAILABLE;
        Key key = new Key(device, alias, Long.toString(UUID.randomUUID().getLeastSignificantBits() & 0x7fff_ffffL));
        Pending pending = null;
        try {
            var cache = sessions.getIfAvailable();
            var factory = strategies.getIfAvailable();
            var peer = cache == null ? null : cache.getToDevice(device);
            if (factory == null || peer == null || peer.getIp() == null || peer.getPort() <= 0
                || !"UDP".equalsIgnoreCase(peer.getTransport())) return Outcome.UNAVAILABLE;
            var entry = new Pending(peer.getIp(), peer.getPort(), new CompletableFuture<>());
            if (waiting.putIfAbsent(key, entry) != null) return Outcome.UNAVAILABLE;
            pending = entry;
            var control = new DeviceControlGuard("DeviceControl", key.sn(), alias);
            control.setGuardCmd(armed ? "SetGuard" : "ResetGuard");
            factory.getStrategy("server", "MESSAGE").execute(CommandContext.builder().role("server").commandType("MESSAGE")
                .fromDevice(supplier.getServerFromDevice()).toDevice(peer).body(control).build());
            return pending.result().get(4, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return Outcome.UNCONFIRMED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.UNCONFIRMED;
        } catch (Exception e) {
            return Outcome.UNAVAILABLE;
        } finally {
            if (pending != null) waiting.remove(key, pending);
            slots.release();
        }
    }

    void accept(SIPRequest request, String alias, String sn, String result) {
        var key = new Key(SipUtils.getUserIdFromFromHeader(request), alias, sn);
        var pending = waiting.get(key);
        if (pending == null || request.getRemoteAddress() == null
            || !pending.ip().equals(request.getRemoteAddress().getHostAddress()) || pending.port() != request.getRemotePort()) return;
        if ("OK".equals(result)) pending.result().complete(Outcome.EXECUTED);
        if ("ERROR".equals(result)) pending.result().complete(Outcome.REJECTED);
    }
}
