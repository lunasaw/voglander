package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.gb28181.common.entity.control.DeviceControlBase;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerControlResultEvent;
import io.github.lunasaw.gb28181.common.entity.control.DeviceControlGuard;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import java.util.function.Function;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** 通道控制共用有界的应答关联表，SIP 事务成功不能替代下级执行结果。 */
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
    private final AtomicInteger serial = new AtomicInteger(ThreadLocalRandom.current().nextInt(100_000, 999_999));
    private record Pending(String ip, int port, String transport, CompletableFuture<Outcome> result) {}

    public Outcome send(String device, String alias, boolean armed) {
        return execute(device, alias, true, sn -> {
            var guard = new DeviceControlGuard("DeviceControl", sn, alias);
            guard.setGuardCmd(armed ? "SetGuard" : "ResetGuard");
            return guard;
        });
    }

    Outcome execute(String device, String alias, boolean expectReply, Function<String, DeviceControlBase> command) {
        if (channels.getDtoByDeviceId(device, alias) == null || !slots.tryAcquire()) return Outcome.UNAVAILABLE;
        String sn = Integer.toString(serial.updateAndGet(value -> value >= 999_999 ? 100_000 : value + 1));
        Key key = new Key(device, alias, sn);
        Pending pending = null;
        try {
            var cache = sessions.getIfAvailable();
            var factory = strategies.getIfAvailable();
            var peer = cache == null ? null : cache.getToDevice(device);
            if (factory == null || peer == null || !device.equals(peer.getUserId())
                || peer.getIp() == null || peer.getPort() <= 0 || peer.getPort() > 65535
                || !("UDP".equalsIgnoreCase(peer.getTransport()) || "TCP".equalsIgnoreCase(peer.getTransport()))) {
                return Outcome.UNAVAILABLE;
            }
            var control = command.apply(sn);
            if (control == null || !alias.equals(control.getDeviceId()) || !sn.equals(control.getSn())
                || !"DeviceControl".equals(control.getCmdType())) return Outcome.UNAVAILABLE;
            var entry = new Pending(peer.getIp(), peer.getPort(), peer.getTransport(), new CompletableFuture<>());
            if (waiting.putIfAbsent(key, entry) != null) return Outcome.UNAVAILABLE;
            pending = entry;
            String callId = factory.getStrategy("server", "MESSAGE").execute(CommandContext.builder().role("server").commandType("MESSAGE")
                .fromDevice(supplier.getServerFromDevice()).toDevice(peer).body(control).build());
            if (callId == null || callId.isBlank()) return Outcome.UNAVAILABLE;
            if (!expectReply) return Outcome.UNCONFIRMED;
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

    void accept(ServerControlResultEvent event) {
        var key = new Key(event.deviceId(), event.targetId(), event.sn());
        var pending = waiting.get(key);
        if (pending == null || !pending.transport().equalsIgnoreCase(event.transport())
            || !pending.ip().equals(event.sourceAddress()) || pending.port() != event.sourcePort()) return;
        String result = event.result();
        if ("OK".equals(result)) pending.result().complete(Outcome.EXECUTED);
        if ("ERROR".equals(result)) pending.result().complete(Outcome.REJECTED);
    }
}
