package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.gbproxy.server.api.ingress.GbAlarmReceipt;
import io.github.lunasaw.gbproxy.server.api.ingress.GbRegistrationSession;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.manager.event.EventRegistrationChanged;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.event.EventRegistrationSnapshot;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * A verified REGISTER can install one immutable lookup. The SIP read path only consults this map.
 * No caller may rebuild a missing alarm receipt from its XML ID or from the current inventory.
 */
@Slf4j
@Component
public final class GbRegistrationBindings {

    public record Registration(GbRegistrationSession session) implements DeviceEvent.Ingress {
        @Override public String toString() { return "GbRegistration"; }
    }

    public record Alarm(GbAlarmReceipt receipt) implements DeviceEvent.Ingress {
        @Override public String toString() { return "GbAlarm"; }
    }

    private record Binding(UUID generation, ResolvedEventSource identity) {
        @Override public String toString() { return "GbBinding"; }
    }

    private final EventRegistrationIdentityManager registrations;
    private final Map<String, GbRegistrationSession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong registrationsSeen = new AtomicLong();

    public GbRegistrationBindings(EventRegistrationIdentityManager registrations) {
        this.registrations = registrations;
    }

    public void registered(DeviceEvent event) {
        if (!(event.ingress() instanceof Registration registration)) {
            return;
        }
        GbRegistrationSession session = registration.session();
        if (session == null || !session.senderId().equals(event.deviceId()) || !session.isCurrent()) {
            return;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { bind(session); }
                });
            }
        } else {
            bind(session);
        }
    }

    private void bind(GbRegistrationSession session) {
        try {
            if (!session.isCurrent() || session.receivedAt() == null || session.generation() == null) {
                return;
            }
            var snapshot = registrations.currentSnapshotAt("GB28181", session.senderId(), session.receivedAt());
            if (snapshot.isEmpty()) {
                log.warn("device_event_binding protocol=GB28181 result=registration_unavailable");
                return;
            }
            Map<String, Binding> lookup = index(session.generation(), snapshot.get());
            // Never perform database work or acquire the lifecycle map lock from this lookup.
            if (!session.bind(lookup::get)) {
                return;
            }
            sessions.compute(session.senderId(), (key, previous) -> {
                if (!session.isCurrent()) {
                    return previous;
                }
                if (previous != null && previous != session && previous.isCurrent()) {
                    if (!previous.receivedAt().isBefore(session.receivedAt())) {
                        session.invalidate();
                        if (previous.receivedAt().equals(session.receivedAt())) {
                            previous.invalidate();
                            return null;
                        }
                        return previous;
                    }
                    previous.invalidate();
                }
                return session;
            });
            if ((registrationsSeen.incrementAndGet() & 127) == 0) {
                sessions.entrySet().removeIf(entry -> !entry.getValue().isCurrent());
            }
        } catch (RuntimeException failure) {
            session.invalidate();
            log.warn("device_event_binding protocol=GB28181 result=failed type={}", failure.getClass().getSimpleName());
        }
    }

    private static Map<String, Binding> index(UUID generation, EventRegistrationSnapshot snapshot) {
        Map<String, Binding> identities = new HashMap<>();
        var device = snapshot.device();
        identities.put(device.deviceId(), new Binding(generation, device));
        var ambiguous = new HashSet<String>();
        for (var channel : snapshot.channels()) {
            if (!device.siteId().equals(channel.siteId()) || !device.registrationId().equals(channel.registrationId())
                    || !device.deviceId().equals(channel.deviceId()) || !device.protocol().equals(channel.protocol())
                    || identities.putIfAbsent(channel.channelId(), new Binding(generation, channel)) != null) {
                ambiguous.add(channel.channelId());
            }
        }
        ambiguous.forEach(identities::remove);
        return Map.copyOf(identities);
    }

    static ResolvedEventSource boundSource(GbAlarmReceipt receipt) {
        if (receipt == null || !(receipt.binding() instanceof Binding bound) || receipt.session() == null) {
            return null;
        }
        var session = receipt.session();
        var source = bound.identity();
        String expected = source.channelId() == null ? source.deviceId() : source.channelId();
        Instant at = receipt.receivedAt();
        if (!session.isCurrent() || !bound.generation().equals(session.generation())
                || !source.deviceId().equals(session.senderId()) || !expected.equals(receipt.deviceId())
                || at == null || at.isBefore(session.receivedAt()) || !at.isBefore(session.expiresAt())) {
            return null;
        }
        return source;
    }

    public void disconnected(DeviceEvent event) {
        if (event.ingress() instanceof Registration registration && registration.session() != null) {
            var session = registration.session();
            session.invalidate();
            sessions.remove(session.senderId(), session);
        }
    }

    @EventListener
    public void changed(EventRegistrationChanged change) {
        if ("GB28181".equals(change.protocol())) {
            var previous = sessions.remove(change.deviceId());
            if (previous != null) {
                previous.invalidate();
            }
        }
    }

    @PreDestroy
    public void close() {
        sessions.values().forEach(GbRegistrationSession::invalidate);
        sessions.clear();
    }
}
