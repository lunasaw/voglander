package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import io.github.lunasaw.gb28181.common.entity.utils.GbUtil;
import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.channels.DatagramChannel;
import java.net.StandardProtocolFamily;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
    private static final int MAX_SESSIONS = 12;
    private static final long NEGOTIATE_MS = 8_000, SILENCE_MS = 3_500, MAX_MS = 45_000;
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
    private final boolean sdkSupportsTalk;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "gb-talk-audio"); t.setDaemon(true); return t;
    });
    private final Map<String, Talk> sessions = new HashMap<>();
    private final Map<String, Talk> calls = new HashMap<>();
    private final Map<String, Retired> retired = new HashMap<>();

    private record Retired(long until, boolean lateBye) {}
    public record State(String id, String state, long expiresAt, boolean duplex) {}

    private static final class Talk {
        final String token = UUID.randomUUID().toString();
        final String device, channel, owner;
        final int ssrc;
        final Inet4Address peer;
        final DatagramChannel socket;
        final boolean duplex;
        final ArrayDeque<byte[]> downlink = new ArrayDeque<>();
        final long created;
        final ArrayDeque<byte[]> frames = new ArrayDeque<>();
        String call;
        GbTalkRtp rtp;
        GbTalkRtp.Receiver receiver;
        long deadline, nextFrame;

        Talk(String device, String channel, String owner, Inet4Address peer, DatagramChannel socket,
             int ssrc, long created, boolean duplex) {
            this.device = device;
            this.channel = channel;
            this.owner = owner;
            this.peer = peer;
            this.socket = socket;
            this.ssrc = ssrc;
            this.duplex = duplex;
            this.created = created;
            this.deadline = created + NEGOTIATE_MS;
        }
        State state() { return new State(token, rtp == null ? "negotiating" : "ready", deadline, duplex); }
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
        this.advertisedIp = advertisedIp.strip();
        this.advertised = numericAddress(this.advertisedIp);
        this.bind = numericAddress(bindIp);
    }

    @PostConstruct
    void beginTicks() {
        if (!allowed.isEmpty() && sdkSupportsTalk) ticker.scheduleWithFixedDelay(this::tick, 0, 5, TimeUnit.MILLISECONDS);
        else if (!allowed.isEmpty()) LOG.warn("GB28181 Talk disabled: the installed SIP SDK does not expose the audio SDP contract");
    }

    public boolean enabled(String device, String channel) {
        return sdkSupportsTalk && bind != null && advertised != null && !advertised.isAnyLocalAddress() && allowed.contains(device + "/" + channel);
    }

    public synchronized State start(String device, String channel, String owner, boolean duplex) {
        if (!enabled(device, channel)) throw error(HttpStatus.UNPROCESSABLE_ENTITY, "此通道未启用国标语音喊话");
        Inet4Address peer = peers.peer(device, channel);
        if (sessions.size() >= MAX_SESSIONS) throw error(HttpStatus.TOO_MANY_REQUESTS, "喊话席位已满");
        if (sessions.values().stream().anyMatch(s -> s.device.equals(device) && s.channel.equals(channel)))
            throw error(HttpStatus.CONFLICT, "该通道正在喊话");
        Talk talk;
        try {
            String ssrc = GbUtil.genSsrc(channel);
            talk = new Talk(device, channel, owner, peer, openSocket(),
                Integer.parseUnsignedInt(ssrc), System.currentTimeMillis(), duplex);
            sessions.put(talk.token, talk);
            try {
                var call = commands.invite(device, channel, advertisedIp, ((InetSocketAddress) talk.socket.getLocalAddress()).getPort(), ssrc, duplex);
                if (call == null || call.isBlank())
                    throw error(HttpStatus.BAD_GATEWAY, "国标设备喊话信令未发出");
                talk.call = call;
                calls.put(talk.call, talk);
            } catch (RuntimeException | IOException failure) {
                finish(talk, false);
                throw failure;
            }
        } catch (IOException failure) {
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "无法分配音频端口");
        }
        LOG.info("[AUDIT] talk opened actor={} device={} channel={}", owner, device, channel);
        return talk.state();
    }

    public synchronized State status(String id, String owner) { return owned(id, owner).state(); }

    public synchronized void audio(String id, String owner, byte[] pcm) {
        var s = owned(id, owner);
        if (s.rtp == null) throw error(HttpStatus.CONFLICT, "尚未协商音频");
        int bytes = GbTalkRtp.PCM_BYTES;
        if (pcm.length == 0 || pcm.length % bytes != 0 || pcm.length > bytes * 5)
            throw error(HttpStatus.BAD_REQUEST, "需要 8 kHz 单声道 16 位 PCM 帧");
        if (s.frames.size() + pcm.length / bytes > QUEUE_FRAMES)
            throw error(HttpStatus.TOO_MANY_REQUESTS, "音频队列已满");
        for (int i = 0; i < pcm.length; i += bytes) s.frames.addLast(Arrays.copyOfRange(pcm, i, i + bytes));
        s.deadline = Math.min(s.created + MAX_MS, System.currentTimeMillis() + SILENCE_MS);
    }

    public synchronized byte[] downlink(String id, String owner) {
        var talk = owned(id, owner);
        if (!talk.duplex || talk.receiver == null || talk.downlink.isEmpty()) return new byte[0];
        var output = new java.io.ByteArrayOutputStream(1920);
        while (!talk.downlink.isEmpty() && output.size() + talk.downlink.peekFirst().length <= 3200)
            output.writeBytes(talk.downlink.removeFirst());
        return output.toByteArray();
    }

    public synchronized void stop(String id, String owner) {
        finish(owned(id, owner), true);
    }

    public synchronized boolean inviteOk(String callId, String device, String answer) {
        if (callId == null) return false;
        var talk = calls.get(callId);
        if (talk == null) {
            var old = retired.get(callId);
            if (old == null) return false;
            if (old.lateBye()) {
                retired.put(callId, new Retired(old.until(), false));
                sendBye(callId);
            }
            return true;
        }
        if (!talk.channel.equals(device) && !talk.device.equals(device)) return true;
        if (talk.rtp != null) return true;
        try {
            var target = GbTalkRtp.answer(answer, talk.peer, talk.duplex);
            talk.rtp = new GbTalkRtp(talk.socket, target, talk.ssrc);
            if (talk.duplex) talk.receiver = new GbTalkRtp.Receiver(target);
            talk.deadline = Math.min(talk.created + MAX_MS, System.currentTimeMillis() + SILENCE_MS);
        } catch (IllegalArgumentException refusal) {
            finish(talk, true);
        }
        return true;
    }

    public synchronized boolean ended(String call, String device) {
        if (call == null) return false;
        var s = calls.get(call);
        if (s == null) return retired.containsKey(call);
        if (s.channel.equals(device) || s.device.equals(device)) finish(s, false);
        return true;
    }

    public synchronized void deviceOffline(String device) {
        for (var s : List.copyOf(sessions.values())) if (s.device.equals(device)) finish(s, true);
    }

    private synchronized void tick() {
        long now = System.currentTimeMillis();
        retired.values().removeIf(r -> r.until() <= now);
        for (var s : List.copyOf(sessions.values())) {
            if (now >= s.deadline) {
                finish(s, true);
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
                if (s.rtp != null && !s.frames.isEmpty() && System.nanoTime() >= s.nextFrame) {
                    s.rtp.send(s.frames.removeFirst(), 0);
                    s.nextFrame = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20);
                }
            } catch (IOException failure) {
                finish(s, true);
            }
        }
    }

    private Talk owned(String id, String owner) {
        var s = sessions.get(id);
        if (s == null || !s.owner.equals(owner)) throw error(HttpStatus.NOT_FOUND, "喊话会话已关闭或不存在");
        if (s.deadline <= System.currentTimeMillis()) {
            finish(s, true);
            throw error(HttpStatus.GONE, "喊话会话已超时");
        }
        return s;
    }

    private void finish(Talk s, boolean bye) {
        if (sessions.remove(s.token) == null) return;
        s.frames.clear();
        s.downlink.clear();
        try { s.socket.close(); } catch (IOException ignored) { /* lease is already retired */ }
        if (s.call != null) {
            calls.remove(s.call);
            retired.put(s.call, new Retired(System.currentTimeMillis() + 45_000, bye && s.rtp == null));
            if (bye) sendBye(s.call);
        }
        LOG.info("[AUDIT] talk closed actor={} device={} channel={}", s.owner, s.device, s.channel);
    }

    private void sendBye(String call) {
        try { commands.bye(call); }
        catch (RuntimeException ignored) { LOG.warn("Talk SIP BYE could not be dispatched"); }
    }

    @PreDestroy
    synchronized void shutdown() {
        ticker.shutdownNow();
        for (var s : List.copyOf(sessions.values())) finish(s, true);
    }

    private DatagramChannel openSocket() throws IOException {
        var channel = DatagramChannel.open(StandardProtocolFamily.INET);
        try {
            channel.configureBlocking(false);
            return channel.bind(new InetSocketAddress(bind, 0));
        } catch (IOException failure) {
            channel.close();
            throw failure;
        }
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
