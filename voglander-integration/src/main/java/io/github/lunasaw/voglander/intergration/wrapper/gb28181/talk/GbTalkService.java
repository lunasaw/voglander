package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import io.github.lunasaw.gb28181.common.entity.utils.GbUtil;
import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.talk.TalkLease;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.channels.DatagramChannel;
import java.net.StandardProtocolFamily;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Short-lived push-to-talk leases, for a single Voglander talk worker.
 * Audio stays in a bounded RAM queue; there is no audio file, recorder or audit payload.
 */
@Component
public class GbTalkService {
    private static final Logger LOG = LoggerFactory.getLogger(GbTalkService.class);
    private static final int QUEUE_FRAMES = 10;
    private static final long SHUTDOWN_WAIT_SECONDS = 5;
    private final Signaling commands;
    private final PeerRegistry peers;

    interface Signaling {
        String invite(String device, String channel, String ip, int port, String ssrc, boolean duplex);
        void bye(String call);
    }

    interface PeerRegistry {
        Inet4Address peer(String device, String channel);
    }
    private final Set<String> allowed;
    private final String advertisedIp;
    private final Inet4Address advertised;
    private final Inet4Address bind;
    private int firstPort;
    private int lastPort;
    @Value("${voglander.gb-talk.reverse-broadcast:false}")
    private boolean reverseBroadcast;

    @Value("${voglander.gb-talk.port-range:}")
    void setPortRange(String range) {
        if (range == null || range.isBlank()) return;
        var match = java.util.regex.Pattern.compile("(\\d{1,5})-(\\d{1,5})").matcher(range.trim());
        if (!match.matches()) throw new IllegalArgumentException("Invalid GB talk UDP port range");
        int low = Integer.parseInt(match.group(1));
        int high = Integer.parseInt(match.group(2));
        if (low < 1 || high > 65535 || high < low) throw new IllegalArgumentException("Invalid GB talk UDP port range");
        firstPort = low;
        lastPort = high;
    }
    private final boolean sdkSupportsTalk;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "gb-talk-audio"); t.setDaemon(true); return t;
    });
    private final ExecutorService cleanup;
    // Only unresolved call IDs wait for INVITE publication. The audio ticker never acquires this lock.
    private final Object inviteDispatch = new Object();
    private CompletableFuture<Void> registeringCall;
    private boolean shuttingDown;

    private final Map<String, Talk> sessions = new HashMap<>();
    private final Map<String, Talk> calls = new HashMap<>();
    private final Map<String, Retired> retired = new HashMap<>();

    private record InviteResult(State state, Talk compensate) {}
    private record Retired(long until, boolean lateBye, String sessionToken) {}
    public record State(String id, String state, long expiresAt, boolean duplex) {}

    private static final class Talk {
        final String token = UUID.randomUUID().toString();
        final TalkLease lease;
        final int ssrc;
        final Inet4Address peer;
        final DatagramChannel socket;
        final boolean duplex;
        final ArrayDeque<byte[]> downlink = new ArrayDeque<>();
        final ArrayDeque<byte[]> frames = new ArrayDeque<>();
        // Closing sessions keep their seat until signaling completes, but are inaccessible by token.
        final CompletableFuture<Void> closeCompleted = new CompletableFuture<>();
        boolean closing;
        boolean repeatBye;
        boolean broadcast;
        boolean claimed;
        boolean answering;
        String call;
        GbTalkRtp rtp;
        GbTalkRtp.Receiver receiver;
        long nextFrame;

        Talk(String device, String channel, String owner, Inet4Address peer, DatagramChannel socket,
             int ssrc, long created, boolean duplex) {
            this.lease = new TalkLease(device, channel, owner, created);
            this.peer = peer;
            this.socket = socket;
            this.ssrc = ssrc;
            this.duplex = duplex;
        }
        State state() { return new State(token, rtp == null ? "negotiating" : "ready", lease.deadline(), duplex); }
    }

    @Autowired
    public GbTalkService(VoglanderServerMediaCommand commands, DeviceManager devices, DeviceChannelManager channels,
        @Value("${voglander.gb-talk.channels:}") String channelsSetting,
        @Value("${voglander.gb-talk.media-ip:}") String advertisedIp,
        @Value("${voglander.gb-talk.bind-ip:0.0.0.0}") String bindIp) {
        this(new Signaling() {
            @Override public String invite(String device, String channel, String ip, int port, String ssrc, boolean duplex) {
                var result = commands.inviteTalk(device, channel, ip, port, ssrc, duplex);
                return result != null && result.isSuccess() ? result.getData() : null;
            }
            @Override public void bye(String call) { commands.sendBye(call); }
        }, (device, channel) -> registeredPeer(devices, channels, device, channel), channelsSetting, advertisedIp, bindIp,
            hasTalkSdpContract());
    }

    GbTalkService(Signaling commands, PeerRegistry peers, String channelsSetting, String advertisedIp, String bindIp) {
        this(commands, peers, channelsSetting, advertisedIp, bindIp, true);
    }

    private GbTalkService(Signaling commands, PeerRegistry peers, String channelsSetting, String advertisedIp,
                          String bindIp, boolean sdkSupportsTalk) {
        this.commands = commands;
        this.sdkSupportsTalk = sdkSupportsTalk;
        this.peers = peers;
        this.allowed = Arrays.stream(channelsSetting.split(",")).map(String::strip)
            .filter(s -> s.matches("[0-9]{20}/[0-9]{20}")).collect(Collectors.toUnmodifiableSet());
        // Each queued close still owns one configured target. The ticker can never fill this queue twice per target.
        this.cleanup = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(Math.max(1, allowed.size())), r -> {
                var thread = new Thread(r, "gb-talk-cleanup");
                thread.setDaemon(true);
                return thread;
            });
        this.advertisedIp = advertisedIp.strip();
        this.advertised = numericAddress(this.advertisedIp);
        this.bind = numericAddress(bindIp);
    }

    @PostConstruct
    synchronized void beginTicks() {
        if (shuttingDown) return;
        if (!allowed.isEmpty() && sdkSupportsTalk) ticker.scheduleWithFixedDelay(this::tick, 0, 5, TimeUnit.MILLISECONDS);
        else if (!allowed.isEmpty()) LOG.warn("GB28181 Talk disabled: the installed SIP SDK does not expose the audio SDP contract");
    }

    public boolean enabled(String device, String channel) {
        return sdkSupportsTalk && bind != null && advertised != null && !advertised.isAnyLocalAddress() && allowed.contains(device + "/" + channel);
    }

    /** A device-only Broadcast command is unambiguous only on a single configured talk target. */
    public String broadcastChannel(String device) {
        if (!reverseBroadcast || device == null) return null;
        var targets = allowed.stream().filter(id -> id.startsWith(device + "/")).toList();
        if (targets.size() != 1) return null;
        String channel = targets.get(0).substring(device.length() + 1);
        return enabled(device, channel) ? channel : null;
    }

    /** Reserve before sending the MESSAGE so an immediate device INVITE cannot race registration. */
    public synchronized State prepareBroadcast(String device, String channel, String owner) {
        if (shuttingDown || channel == null || !channel.equals(broadcastChannel(device)))
            throw error(HttpStatus.UNPROCESSABLE_ENTITY, "此设备未启用语音广播");
        var session = reserve(device, channel, owner, admit(device, channel), false, GbUtil.genSsrc(channel));
        session.broadcast = true;
        return session.state();
    }

    public void cancelBroadcast(String id, String owner) {
        Talk bye;
        synchronized (this) {
            var s = sessions.get(id);
            if (s == null || !s.broadcast || !s.lease.owner().equals(owner)) return;
            bye = close(s, true);
        }
        dispatchClose(bye);
    }

    interface BroadcastAnswer {
        void send(String ip, int port) throws Exception;
    }

    boolean acceptBroadcast(String device, String channel, String call, String offer, int ssrc,
                            BroadcastAnswer answer) throws Exception {
        Talk session;
        InetSocketAddress destination;
        synchronized (this) {
            if (shuttingDown || call == null || calls.containsKey(call) || retired.containsKey(call)) return false;
            session = sessions.values().stream().filter(s -> s.broadcast && !s.closing && !s.answering
                && s.call == null && s.lease.device().equals(device) && s.lease.channel().equals(channel))
                .findFirst().orElse(null);
            if (session == null || session.lease.expired(System.currentTimeMillis())) return false;
            destination = GbTalkRtp.answer(offer, session.peer, false);
            session.answering = true;
        }

        // Never hold the audio ticker lock while writing to a SIP connection.
        boolean sent = false;
        boolean compensate = false;
        try {
            answer.send(advertisedIp, session.socket.socket().getLocalPort());
            sent = true;
        } finally {
            synchronized (this) {
                session.answering = false;
                if (!sent) {
                    close(session, false);
                    release(session);
                } else {
                    session.call = call;
                    if (session.closing) {
                        retire(session, false);
                        compensate = true;
                    } else {
                        session.rtp = new GbTalkRtp(session.socket, destination, ssrc);
                        calls.put(call, session);
                        LOG.info("[AUDIT] broadcast ready actor={} device={} channel={}", session.lease.owner(), device, channel);
                    }
                }
            }
        }
        if (compensate) dispatchClose(session);
        return true;
    }

    public State start(String device, String channel, String owner, boolean duplex) {
        if (!enabled(device, channel)) throw error(HttpStatus.UNPROCESSABLE_ENTITY, "此通道未启用国标语音喊话");
        while (true) {
            CompletableFuture<Void> precedingClose;
            InviteResult result = null;
            synchronized (inviteDispatch) {
                Talk talk = null;
                String ssrc = null;
                int port = 0;
                synchronized (this) {
                    if (shuttingDown) throw error(HttpStatus.BAD_GATEWAY, "国标设备喊话信令未发出");
                    if (!duplex) {
                        for (var s : sessions.values()) {
                            if (s.broadcast && !s.claimed && !s.closing && s.lease.device().equals(device)
                                && s.lease.channel().equals(channel)
                                && TalkLease.access(s.lease, owner, System.currentTimeMillis()) == TalkLease.Access.GRANTED) {
                                s.claimed = true;
                                if (s.rtp != null) s.lease.renew(System.currentTimeMillis());
                                return s.state();
                            }
                        }
                    }
                    precedingClose = closeBeforeStart(device, channel);
                    if (precedingClose == null) {
                        Inet4Address peer = admit(device, channel);
                        ssrc = GbUtil.genSsrc(channel);
                        talk = reserve(device, channel, owner, peer, duplex, ssrc);
                        port = talk.socket.socket().getLocalPort();
                        registeringCall = new CompletableFuture<>();
                    }
                }
                if (talk != null) result = invite(talk, ssrc, port);
            }
            if (result != null) {
                dispatchClose(result.compensate());
                return result.state();
            }
            precedingClose.join();
        }
    }

    private CompletableFuture<Void> closeBeforeStart(String device, String channel) {
        var leases = sessions.values().stream().map(s -> s.lease).toList();
        boolean full = TalkLease.admit(leases, device, channel) == TalkLease.Admission.FULL;
        return sessions.values().stream()
            .filter(s -> s.closing && (full || s.lease.device().equals(device) && s.lease.channel().equals(channel)))
            .map(s -> s.closeCompleted).findFirst().orElse(null);
    }

    private Inet4Address admit(String device, String channel) {
        Inet4Address peer = peers.peer(device, channel);
        var active = sessions.values().stream().map(session -> session.lease).toList();
        return switch (TalkLease.admit(active, device, channel)) {
            case FULL -> throw error(HttpStatus.TOO_MANY_REQUESTS, "喊话席位已满");
            case BUSY -> throw error(HttpStatus.CONFLICT, "该通道正在喊话");
            case AVAILABLE -> peer;
        };
    }

    private Talk reserve(String device, String channel, String owner, Inet4Address peer, boolean duplex, String ssrc) {
        try {
            int numericSsrc = Integer.parseUnsignedInt(ssrc);
            var talk = new Talk(device, channel, owner, peer, openSocket(), numericSsrc, System.currentTimeMillis(), duplex);
            sessions.put(talk.token, talk);
            return talk;
        } catch (IOException failure) {
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "无法分配音频端口");
        }
    }

    private InviteResult invite(Talk talk, String ssrc, int port) {
        String call = null;
        InviteResult result;
        try {
            call = commands.invite(talk.lease.device(), talk.lease.channel(), advertisedIp, port, ssrc, talk.duplex);
            if (call == null || call.isBlank())
                throw error(HttpStatus.BAD_GATEWAY, "国标设备喊话信令未发出");
        } finally {
            synchronized (this) {
                if (call == null || call.isBlank()) {
                    close(talk, false);
                    release(talk);
                } else {
                    talk.call = call;
                    if (talk.closing) {
                        retire(talk, true);
                    } else {
                        calls.put(call, talk);
                        LOG.info("[AUDIT] talk opened actor={} device={} channel={}",
                            talk.lease.owner(), talk.lease.device(), talk.lease.channel());
                    }
                }
                result = new InviteResult(talk.state(), talk.closing ? talk : null);
                registeringCall.complete(null);
                registeringCall = null;
            }
        }
        return result;
    }

    public State status(String id, String owner) { return withOwned(id, owner, Talk::state); }

    public void audio(String id, String owner, byte[] pcm) {
        withOwned(id, owner, s -> {
            if (s.rtp == null) throw error(HttpStatus.CONFLICT, "尚未协商音频");
            int bytes = GbTalkRtp.PCM_BYTES;
            if (pcm.length == 0 || pcm.length % bytes != 0 || pcm.length > bytes * 5)
                throw error(HttpStatus.BAD_REQUEST, "需要 8 kHz 单声道 16 位 PCM 帧");
            if (s.frames.size() + pcm.length / bytes > QUEUE_FRAMES)
                throw error(HttpStatus.TOO_MANY_REQUESTS, "音频队列已满");
            if (s.frames.isEmpty() && System.nanoTime() - s.nextFrame >= TimeUnit.MILLISECONDS.toNanos(20)) {
                s.nextFrame = 0; // start a fresh sample clock after silence
            }
            for (int i = 0; i < pcm.length; i += bytes) s.frames.addLast(Arrays.copyOfRange(pcm, i, i + bytes));
            s.lease.renew(System.currentTimeMillis());
            return null;
        });
    }

    public byte[] downlink(String id, String owner) {
        return withOwned(id, owner, talk -> {
            if (!talk.duplex || talk.receiver == null || talk.downlink.isEmpty()) return new byte[0];
            var output = new java.io.ByteArrayOutputStream(1920);
            while (!talk.downlink.isEmpty() && output.size() + talk.downlink.peekFirst().length <= 3200)
                output.writeBytes(talk.downlink.removeFirst());
            return output.toByteArray();
        });
    }

    public void stop(String id, String owner) {
        dispatchClose(withOwned(id, owner, talk -> close(talk, true)));
    }

    private void awaitCallRegistration(String callId) {
        CompletableFuture<Void> registration;
        synchronized (this) {
            registration = registeringCall;
            if (registration == null || calls.containsKey(callId) || retired.containsKey(callId)) return;
        }
        // The SDK allocates the ID inside invite(). Preserve fallback routing for unrelated events
        // and never wait for publication from a callback on the INVITE caller itself.
        if (!Thread.holdsLock(inviteDispatch)) registration.join();
    }

    public boolean inviteOk(String callId, String device, String answer) {
        if (callId == null) return false;
        awaitCallRegistration(callId);
        Talk close = null;
        boolean lateBye = false;
        synchronized (this) {
            var talk = calls.get(callId);
            if (talk == null) {
                var old = retired.get(callId);
                if (old == null) return false;
                if (old.lateBye()) {
                    retired.put(callId, new Retired(old.until(), false, old.sessionToken()));
                    var closingTalk = sessions.get(old.sessionToken());
                    if (closingTalk != null) closingTalk.repeatBye = true;
                    else lateBye = true;
                }
            } else if ((talk.lease.channel().equals(device) || talk.lease.device().equals(device)) && talk.rtp == null) {
                try {
                    var target = GbTalkRtp.answer(answer, talk.peer, talk.duplex);
                    talk.rtp = new GbTalkRtp(talk.socket, target, talk.ssrc);
                    if (talk.duplex) talk.receiver = new GbTalkRtp.Receiver(target);
                    talk.lease.renew(System.currentTimeMillis());
                } catch (IllegalArgumentException refusal) {
                    close = close(talk, true);
                }
            }
        }
        dispatchClose(close);
        if (lateBye) sendBye(callId);
        return true;
    }

    public boolean ended(String call, String device) {
        if (call == null) return false;
        awaitCallRegistration(call);
        synchronized (this) {
            var s = calls.get(call);
            if (s == null) return retired.containsKey(call);
            if (s.lease.channel().equals(device) || s.lease.device().equals(device)) close(s, false);
            return true;
        }
    }

    public void deviceOffline(String device) {
        List<Talk> closing = new ArrayList<>();
        synchronized (this) {
            for (var s : List.copyOf(sessions.values())) {
                if (s.lease.device().equals(device)) {
                    var bye = close(s, true);
                    if (bye != null) closing.add(bye);
                }
            }
        }
        closing.forEach(this::dispatchClose);
    }

    private synchronized void tick() {
        if (shuttingDown) return;
        long now = System.currentTimeMillis();
        retired.values().removeIf(r -> r.until() <= now && !sessions.containsKey(r.sessionToken()));
        for (var s : List.copyOf(sessions.values())) {
            if (s.closing) continue;
            if (s.lease.expired(now)) {
                closeOnCleanupWorker(s);
                continue;
            }
            try {
                if (s.receiver != null) {
                    for (int i = 0; i < 12; i++) {
                        var pcm = s.receiver.receive(s.socket);
                        if (pcm == null) break;
                        if (pcm.length == 0) continue;
                        if (s.downlink.size() == 7) s.downlink.removeFirst();
                        s.downlink.addLast(pcm);
                    }
                }
                long clock = System.nanoTime();
                if (s.rtp != null && !s.frames.isEmpty() && (s.nextFrame == 0 || clock - s.nextFrame >= 0)) {
                    s.rtp.send(s.frames.removeFirst(), 0);
                    // Keep the 8 kHz sample clock. Adding 20 ms after each late poll slowly fills the queue.
                    // Recover at most one queued frame per poll after a scheduling pause, bounded by the queue.
                    long frame = TimeUnit.MILLISECONDS.toNanos(20);
                    s.nextFrame = s.nextFrame == 0 ? clock + frame
                        : Math.max(s.nextFrame + frame, clock - (QUEUE_FRAMES - 1) * frame);
                }
            } catch (IOException failure) {
                closeOnCleanupWorker(s);
            }
        }
    }

    private void closeOnCleanupWorker(Talk talk) {
        Talk bye = close(talk, true);
        if (bye != null) cleanup.execute(() -> dispatchClose(bye));
    }

    private <T> T withOwned(String id, String owner, Function<Talk, T> operation) {
        Talk bye;
        synchronized (this) {
            var s = sessions.get(id);
            var lease = s == null || s.closing ? null : s.lease;
            switch (TalkLease.access(lease, owner, System.currentTimeMillis())) {
                case MISSING -> throw error(HttpStatus.NOT_FOUND, "喊话会话已关闭或不存在");
                case GRANTED -> { return operation.apply(s); }
                case EXPIRED -> bye = close(s, true);
                default -> throw new IllegalStateException("Unknown talk access");
            }
        }
        dispatchClose(bye);
        throw error(HttpStatus.GONE, "喊话会话已超时");
    }

    // Called under the state lock. The caller owns any returned SIP close and dispatches it after unlocking.
    private Talk close(Talk s, boolean bye) {
        if (s.closing) return null;
        s.closing = true;
        s.frames.clear();
        s.downlink.clear();
        try { s.socket.close(); } catch (IOException ignored) { /* lease is already closed locally */ }
        LOG.info("[AUDIT] talk closed actor={} device={} channel={}", s.lease.owner(), s.lease.device(), s.lease.channel());
        if (s.call == null) {
            // A dispatched INVITE owns its reservation until it can release or compensate.
            if (s.broadcast && !s.answering) release(s);
            return null;
        }
        calls.remove(s.call, s);
        retire(s, bye && s.rtp == null);
        if (bye) return s;
        release(s);
        return null;
    }

    private void retire(Talk s, boolean lateBye) {
        retired.put(s.call, new Retired(System.currentTimeMillis() + 45_000, lateBye, s.token));
    }

    private void release(Talk s) {
        sessions.remove(s.token, s);
        s.closeCompleted.complete(null);
    }

    private void dispatchClose(Talk s) {
        if (s == null) return;
        boolean released = false;
        try {
            sendBye(s.call);
            synchronized (this) {
                if (!s.repeatBye) {
                    release(s);
                    released = true;
                }
            }
            if (!released) sendBye(s.call);
        } finally {
            if (!released) {
                synchronized (this) {
                    release(s);
                }
            }
        }
    }

    private void sendBye(String call) {
        try { commands.bye(call); }
        catch (RuntimeException ignored) { LOG.warn("Talk SIP BYE could not be dispatched"); }
    }

    @PreDestroy
    void shutdown() {
        CompletableFuture<Void> drained;
        synchronized (this) {
            if (shuttingDown) return;
            shuttingDown = true;
            ticker.shutdownNow();
            var remaining = List.copyOf(sessions.values());
            remaining.forEach(this::closeOnCleanupWorker);
            drained = CompletableFuture.allOf(remaining.stream().map(s -> s.closeCompleted).toArray(CompletableFuture[]::new));
            cleanup.shutdown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SHUTDOWN_WAIT_SECONDS);
        try {
            drained.get(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!cleanup.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                LOG.warn("Talk SIP cleanup worker is still exiting after shutdown");
            }
        } catch (TimeoutException timeout) {
            LOG.warn("Talk SIP cleanup is still draining after shutdown");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            LOG.warn("Talk SIP cleanup did not complete normally", failure);
        }
    }

    private DatagramChannel openSocket() throws IOException {
        for (int port = firstPort; port <= lastPort; port++) {
            var channel = DatagramChannel.open(StandardProtocolFamily.INET);
            try {
                channel.configureBlocking(false);
                return channel.bind(new InetSocketAddress(bind, port));
            } catch (IOException failure) {
                channel.close();
                if (!(failure instanceof java.net.BindException) || port == lastPort) throw failure;
            }
        }
        throw new java.net.BindException("No available GB talk UDP port");
    }

    private static Inet4Address registeredPeer(DeviceManager devices, DeviceChannelManager channels,
                                                String device, String channel) {
        var row = devices.getDtoByDeviceId(device);
        var protocol = row == null ? null : DeviceAgreementEnum.getByType(row.getType());
        if (protocol != DeviceAgreementEnum.GB28181_IPC && protocol != DeviceAgreementEnum.GB28181_NVR)
            throw error(HttpStatus.NOT_FOUND, "找不到国标设备");
        var target = channels.getDtoByDeviceId(device, channel);
        Inet4Address peer = numericAddress(row.getIp());
        if (target == null || peer == null || peer.isAnyLocalAddress()
            || !Objects.equals(row.getStatus(), DeviceConstant.Status.ONLINE)
            || !Objects.equals(target.getStatus(), DeviceConstant.Status.ONLINE))
            throw error(HttpStatus.CONFLICT, "设备或通道离线");
        return peer;
    }

    private static Inet4Address numericAddress(String raw) {
        if (raw == null || !raw.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")) return null;
        var split = raw.split("\\.");
        byte[] address = new byte[4];
        for (int i = 0; i < address.length; i++) {
            int n = Integer.parseInt(split[i]); if (n > 255) return null; address[i] = (byte) n;
        }
        if ((address[0] & 255) >= 224 || (address[0] & 255) == 169 && (address[1] & 255) == 254) return null;
        try { return (Inet4Address) InetAddress.getByAddress(address); }
        catch (IOException impossible) { throw new IllegalStateException(impossible); }
    }

    private static boolean hasTalkSdpContract() {
        try {
            ServerCommandSender.class.getMethod("deviceInviteTalk", String.class, String.class,
                String.class, Integer.class, StreamModeEnum.class, String.class, boolean.class);
            return true;
        } catch (NoSuchMethodException oldSdk) {
            return false;
        }
    }

    private static ResponseStatusException error(HttpStatus code, String text) {
        return new ResponseStatusException(code, text);
    }
}
