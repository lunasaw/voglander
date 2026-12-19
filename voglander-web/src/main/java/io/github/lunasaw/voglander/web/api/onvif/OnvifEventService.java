package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.voglander.manager.manager.OnvifAlarmManager.Signal;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Short-lived operator sessions. Camera-side expiration is the fallback if this node goes away. */
@Service
class OnvifEventService {
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final Duration WAIT = Duration.ofSeconds(2);
    private static final long RETAIN_MS = Duration.ofMinutes(10).toMillis();
    private static final int MAX_SESSIONS = 64;
    private static final int MAX_NOTICES = 30;
    private static final int PULL_LIMIT = 15;

    record Notice(long sequence, String topic, String sourceUtc, long receivedAt, Map<String, String> data) {}
    record State(String status, long expiresAt, long lastPulledAt, List<Notice> notices) {}
    private record Key(String owner, String camera) {}

    private static final class Session {
        final ReentrantLock lock = new ReentrantLock();
        final URI address;
        final ArrayDeque<Notice> notices = new ArrayDeque<>();
        EventClient client;
        EventClient.Subscription subscription;
        OnvifRegistry.Camera registered;
        List<Signal> pending = List.of();
        long expiresAt;
        long lastPulledAt;
        long changedAt;
        long sequence;
        Long remoteOffsetMs;
        String status = "IDLE";
        Session(URI address, long now) {
            this.address = address;
            this.changedAt = now;
        }
    }

    @Autowired(required = false)
    private OnvifAlarmNotifications alarms;

    private final OnvifNetwork network;
    private final OnvifClient transport;
    private final Clock clock;
    private final Map<Key, Session> sessions = new LinkedHashMap<>();

    @Autowired
    OnvifEventService(OnvifNetwork network) {
        this(network, new OnvifClient(Duration.ofSeconds(5)), Clock.systemUTC());
    }

    OnvifEventService(OnvifNetwork network, OnvifClient transport, Clock clock) {
        this.network = network;
        this.transport = transport;
        this.clock = clock;
    }

    State state(OnvifRegistry.Camera camera, String owner) {
        return withSession(camera, owner, false, s -> view(s));
    }

    State subscribeRegistered(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials) {
        return subscribe(camera, owner, credentials, true);
    }

    State subscribe(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials) {
        return subscribe(camera, owner, credentials, false);
    }

    private State subscribe(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials, boolean registered) {
        var auth = authentication(credentials);
        return withSession(camera, owner, true, s -> {
            if (s.subscription != null) throw fail(HttpStatus.CONFLICT, "已有活跃的事件订阅");
            URI advertised = transport.services(s.address, auth).get(EventClient.SERVICE);
            if (advertised == null) {
                s.status = "UNSUPPORTED";
                s.changedAt = clock.millis();
                return view(s);
            }
            URI endpoint = serviceAddress(s.address, advertised);
            var client = new EventClient(transport, endpoint);
            var created = client.subscribe(LEASE, auth);
            serviceAddress(endpoint, created.endpoint());
            long endsAt = deadline(s, created.currentTime(), created.terminationTime());
            s.client = client;
            s.subscription = created;
            s.registered = registered && alarms != null && !camera.offlineExample()
                && (OnvifNetwork.Subnet.address(s.address.getHost()) >>> 24) != 127 ? camera : null;
            s.pending = List.of();
            s.status = "ACTIVE";
            s.expiresAt = endsAt;
            s.changedAt = clock.millis();
            return view(s);
        });
    }

    State pullRegistered(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials) {
        return pull(camera, owner, credentials, true);
    }

    State pull(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials) {
        return pull(camera, owner, credentials, false);
    }

    private State pull(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials, boolean registered) {
        var auth = authentication(credentials);
        return withSession(camera, owner, false, s -> {
            requireActive(s);
            var result = s.client.pull(s.subscription, WAIT, PULL_LIMIT, auth);
            long endsAt = deadline(s, result.currentTime(), result.terminationTime());
            long now = clock.millis();
            s.expiresAt = endsAt;
            s.lastPulledAt = now;
            s.changedAt = now;
            for (var entry : result.notifications()) {
                var data = new LinkedHashMap<String, String>();
                entry.data().entrySet().stream().limit(16)
                    .forEach(field -> data.put(shortText(field.getKey(), 100), shortText(field.getValue(), 300)));
                if (s.notices.size() >= MAX_NOTICES) s.notices.removeLast();
                s.notices.addFirst(new Notice(++s.sequence, shortText(entry.topic(), 200),
                    shortText(entry.utc(), 80), now, Map.copyOf(data)));
            }
            if (registered && s.registered != null) {
                if (camera.offlineExample() || !s.registered.node().equals(camera.node())
                    || !s.registered.address().equals(camera.address())) {
                    // 登记漂移后原会话仍可查看通知，但不得把旧待写项交给新归属。
                    s.registered = null;
                    s.pending = List.of();
                } else {
                    s.pending = alarms.accept(camera, s.pending, result.notifications(), MAX_NOTICES);
                }
            }
            return view(s);
        });
    }

    State renew(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials) {
        var auth = authentication(credentials);
        return withSession(camera, owner, false, s -> {
            requireActive(s);
            var renewed = s.client.renew(s.subscription, LEASE, auth);
            long endsAt = deadline(s, renewed.currentTime(), renewed.terminationTime());
            s.subscription = renewed;
            s.expiresAt = endsAt;
            s.changedAt = clock.millis();
            return view(s);
        });
    }

    State unsubscribe(OnvifRegistry.Camera camera, String owner, OnvifSoap.Credentials credentials) {
        var auth = authentication(credentials);
        return withSession(camera, owner, false, s -> {
            requireActive(s);
            s.client.unsubscribe(s.subscription, auth);
            s.subscription = null;
            s.status = "CLOSED";
            s.expiresAt = 0;
            s.changedAt = clock.millis();
            return view(s);
        });
    }

    private URI serviceAddress(URI origin, URI advertised) {
        URI target = network.media(origin, advertised.toString());
        if (!origin.getScheme().equals(target.getScheme()) || port(origin) != port(target)) {
            throw fail(HttpStatus.BAD_GATEWAY, "事件服务与设备登记地址不同源");
        }
        return target;
    }

    private static int port(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80;
    }

    private long deadline(Session session, String remoteNow, String remoteEnd) {
        try {
            long localNow = clock.millis();
            long end = Instant.parse(remoteEnd).toEpochMilli();
            Long offset = session.remoteOffsetMs;
            if (remoteNow != null && !remoteNow.isBlank()) {
                offset = Math.subtractExact(Instant.parse(remoteNow).toEpochMilli(), localNow);
            }
            // WS-Notification Renew may omit CurrentTime; use the last confirmed device clock offset.
            if (offset != null) {
                long estimatedEnd = Math.subtractExact(end, offset);
                long remaining = Math.subtractExact(estimatedEnd, localNow);
                if (remaining > 0 && remaining <= Duration.ofHours(1).toMillis()) {
                    session.remoteOffsetMs = offset;
                    return estimatedEnd;
                }
            }
        } catch (DateTimeParseException | ArithmeticException ex) {
            // The response did not establish a usable lease; do not invent a local expiry.
        }
        throw fail(HttpStatus.BAD_GATEWAY, "设备未返回有效的订阅期限");
    }

    private static String shortText(String value, int max) {
        return value == null ? "" : value.substring(0, Math.min(max, value.length()));
    }

    private void expire(Session s) {
        if (s.subscription != null && s.expiresAt <= clock.millis()) {
            s.subscription = null;
            s.status = "EXPIRED";
            s.changedAt = clock.millis();
        }
    }

    private static State view(Session s) {
        return new State(s.status, s.expiresAt, s.lastPulledAt, List.copyOf(s.notices));
    }

    private static void requireActive(Session s) {
        if (s.subscription == null) throw fail(HttpStatus.CONFLICT, "当前没有活跃的事件订阅");
    }

    private static OnvifClient.Credentials authentication(OnvifSoap.Credentials credentials) {
        if (credentials == null || credentials.username() == null || credentials.username().isBlank()) return null;
        try {
            return new OnvifClient.Credentials(credentials.username(), credentials.password() == null ? "" : credentials.password());
        } catch (IllegalArgumentException ex) {
            throw fail(HttpStatus.BAD_REQUEST, "设备账号或密码长度无效");
        }
    }

    @FunctionalInterface
    private interface Operation { State run(Session session) throws IOException, InterruptedException; }

    private State withSession(OnvifRegistry.Camera camera, String owner, boolean create, Operation operation) {
        URI address = network.device(camera.address());
        Key key = new Key(owner, camera.id());
        Session session;
        synchronized (sessions) {
            long now = clock.millis();
            sessions.entrySet().removeIf(entry -> {
                Session old = entry.getValue();
                if (!old.lock.tryLock()) return false;
                try {
                    return now - Math.max(old.expiresAt, old.changedAt) >= RETAIN_MS;
                } finally {
                    old.lock.unlock();
                }
            });
            session = sessions.get(key);
            if (session != null && !session.lock.tryLock()) throw fail(HttpStatus.CONFLICT, "事件订阅正在处理另一项操作");
            if (session != null && !session.address.equals(address)) {
                session.lock.unlock();
                sessions.remove(key);
                session = null;
            }
            if (session == null) {
                if (!create) {
                    session = new Session(address, now);
                    session.lock.lock();
                } else {
                    if (sessions.size() >= MAX_SESSIONS) throw fail(HttpStatus.TOO_MANY_REQUESTS, "事件订阅容量已满");
                    session = new Session(address, now);
                    session.lock.lock();
                    sessions.put(key, session);
                }
            }
        }
        try {
            expire(session);
            return operation.run(session);
        } catch (OnvifClient.OnvifException ex) {
            if (ex.status() == 401 || ex.status() == 403 || "Camera authentication denied".equals(ex.getMessage())) {
                throw fail(HttpStatus.UNPROCESSABLE_ENTITY, "设备拒绝认证，请检查账号、密码和设备时钟");
            }
            if ("This release does not support WS-Addressing reference parameters".equals(ex.getMessage())) {
                throw fail(HttpStatus.NOT_IMPLEMENTED, "当前 SDK 不支持该设备的事件订阅引用参数");
            }
            throw fail(HttpStatus.BAD_GATEWAY, "设备未确认事件操作");
        } catch (HttpTimeoutException ex) {
            throw fail(HttpStatus.GATEWAY_TIMEOUT, "设备事件操作超时，设备端结果未确认");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw fail(HttpStatus.SERVICE_UNAVAILABLE, "设备事件操作已中断");
        } catch (IOException | IllegalArgumentException ex) {
            throw fail(HttpStatus.BAD_GATEWAY, "设备未返回有效的事件响应");
        } finally {
            session.lock.unlock();
        }
    }

    private static ResponseStatusException fail(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
