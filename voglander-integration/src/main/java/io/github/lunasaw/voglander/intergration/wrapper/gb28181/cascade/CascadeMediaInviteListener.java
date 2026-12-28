package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.gb28181.common.entity.enums.InviteSessionNameEnum;
import io.github.lunasaw.gb28181.common.entity.mansrtsp.ManSrtspRequest;
import io.github.lunasaw.gb28181.common.entity.sdp.GbSessionDescription;
import io.github.lunasaw.gb28181.common.entity.sdp.TransportEnum;
import io.github.lunasaw.gbproxy.client.entity.InviteResponseEntity;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientByeEvent;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientInfoEvent;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientInviteEvent;
import io.github.lunasaw.gbproxy.server.enums.PlayActionEnums;
import io.github.lunasaw.sip.common.enums.ContentTypeEnum;
import io.github.lunasaw.sip.common.transmit.ResponseCmd;
import io.github.lunasaw.sip.common.transmit.SipTransactionRegistry;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.sip.common.utils.XmlUtils;
import io.github.lunasaw.sip.common.service.ServerMessageRequestInterceptor;
import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.gb28181.common.entity.notify.MediaStatusNotify;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.config.ZlmIntegrationConfig;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.entity.rtp.CloseSendRtpReq;
import io.github.lunasaw.zlm.entity.rtp.StartSendRtpReq;
import io.github.lunasaw.zlm.entity.rtp.StartSendRtpResult;
import lombok.AllArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import gov.nist.javax.sip.message.SIPRequest;
import gov.nist.javax.sip.DialogExt;
import gov.nist.javax.sip.stack.MessageChannel;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedInviteGate;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSignaling;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import java.util.List;
import javax.sip.message.Response;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sip.ClientTransaction;
import javax.sip.Dialog;
import javax.sip.DialogState;
import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import javax.sip.message.Request;

/**
 * Stage 4 — 响应上级平台的 INVITE/BYE/INFO，完成双向媒体转发（实时点播 + 回放点播 + 回放控制）。
 *
 * <p>流程：上级 INVITE → 向真实 IPC 拉流（实时 inviteRealTimePlay / 回放 invitePlayBack）
 * → 调用 ZLM startSendRtp 向上级推流 → 回 200 OK（带本端发流 SDP，框架
 * {@link InviteResponseEntity#getAckPlayBody}/{@code getAckPlayBackBody} 构造，sendonly）。
 * 上级 BYE → stopSendRtp；上级 INFO（回放控制 PLAY/PAUSE/SCALE/拖动）→ 透传真实设备
 * {@link VoglanderServerMediaCommand#controlPlayBack}。
 *
 * @author luna
 */
@Slf4j
@TechnicalScheduler(category = TechnicalScheduler.Category.PROTOCOL)
@Component
@ConditionalOnProperty(name = "sip.client.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CascadeMediaInviteListener implements ServerMessageRequestInterceptor {

    private final CascadeChannelManager       cascadeChannelManager;
    private final VoglanderServerMediaCommand serverMediaCommand;

    @Autowired private DeviceManager deviceManager;
    @Autowired private VoglanderSipServerProperties sipServer;

    @Autowired(required = false)
    private ZlmIntegrationConfig              zlmConfig;

    @Autowired(required = false) private ManagedInviteGate managed;
    @Autowired private CascadeInviteAuthorization inviteAuthorization;
    @Autowired private CascadeRtpDestinationPolicy rtpDestinations;
    @Autowired private VoglanderSipClientProperties sipClient;
    @Autowired private List<CascadeLiveSource> liveSources = List.of();
    @Autowired(required = false) private List<CascadeArchiveSource> archiveSources = List.of();
    private final ConcurrentHashMap<String, CascadeLiveSource.Stream> incoming = new ConcurrentHashMap<>();
    private final java.util.Set<String> pendingInvites = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Long> archiveExpiry = new ConcurrentHashMap<>();

    /** callId → 媒体会话上下文（ssrc + 真实设备 + 上级 userId），用于 BYE 停推流；INFO 按 userId 反查。 */
    private final ConcurrentHashMap<String, MediaSession> activeSessions = new ConcurrentHashMap<>();

    @EventListener
    @Async("sipNotifierExecutor")
    public void onInvite(ClientInviteEvent event) {
        String callId = event.getCallId();
        String userId = event.getUserId();
        boolean claimed = false;
        try {
            GbSessionDescription sdp = (GbSessionDescription) event.getSessionDescription();
            if (sdp == null) {
                log.warn("级联 INVITE SDP 为空: callId={}", callId);
                sendInviteError(event);
                return;
            }

            var ctx = SipTransactionRegistry.getContext(event.getTransactionContextKey());
            if (ctx == null || !(ctx.getOriginalEvent().getRequest() instanceof SIPRequest request)
                || !inviteAuthorization.knownUpper(request)) {
                return; // Not a configured cascade peer; do not interfere with Lab.
            }
            var channel = inviteAuthorization.allowedChannel(request);
            if (channel == null) {
                ResponseCmd.sendResponse(Response.NOT_FOUND, ctx.getOriginalEvent(), ctx.getServerTransaction());
                return;
            }
            if (callId == null || !pendingInvites.add(callId)) return;
            claimed = true;
            if (activeSessions.containsKey(callId)) return;
            String cascadeChannelId = channel.getCascadeChannelId();
            String platformId = channel.getPlatformId();

            boolean playback = isPlayback(sdp);
            var target = cascadeChannelManager.forwardingTarget(channel);
            if (target == null) {
                ResponseCmd.sendResponse(Response.NOT_ACCEPTABLE_HERE, ctx.getOriginalEvent(), ctx.getServerTransaction());
                return;
            }
            if (managed != null && managed.receives(platformId, cascadeChannelId)) {
                // Only an explicit pair is managed. No ticket failure can fall through to a legacy media adapter.
                try {
                    if (target != DeviceAgreementEnum.ONVIF_IPC || sdp.getPort() == null || !isRtpSsrc(sdp.getSsrc())
                        || !rtpDestinations.permits(platformId, request.getRemoteAddress(), sdp.getAddress())
                        || (sdp.getTransport() != null && sdp.getTransport().name().contains("TCP"))
                        || (sdp.getSessionType() != InviteSessionNameEnum.PLAY
                            && sdp.getSessionType() != InviteSessionNameEnum.PLAY_BACK)) {
                        throw new IllegalArgumentException("Invalid managed target");
                    }
                    CascadeArchiveSource.Window window = null;
                    if (playback) {
                        var times = parsePlaybackWindow(sdp);
                        window = parseArchiveWindow(times[0], times[1], java.time.Instant.now());
                    }
                    String ssrc = String.format(java.util.Locale.ROOT, "%010d", Long.parseLong(sdp.getSsrc()));
                    var received = ManagedSignaling.received(request, callId, platformId, cascadeChannelId,
                        sdp.getAddress(), sdp.getPort(), ssrc);
                    var relay = managed.receive(received, channel, window == null ? null : window.from(),
                        window == null ? null : window.to());
                    // ClientByeEvent only carries Call-ID. Never let that event tear down a managed resource.
                    sendInviteOk(event, cascadeChannelId, relay.address(), Integer.toString(relay.port()), ssrc, sdp);
                    log.info("Managed cascade INVITE accepted");
                } catch (RuntimeException rejected) {
                    log.info("Managed cascade INVITE rejected: 403 ({})", rejected.getClass().getSimpleName());
                    ResponseCmd.sendResponse(Response.FORBIDDEN, ctx.getOriginalEvent(), ctx.getServerTransaction());
                }
                return;
            }
            var source = liveSources.stream()
                .filter(adapter -> playback ? adapter.supportsNativeArchive(target.getType(), channel.getLocalDeviceId())
                    || adapter.supports(target.getType(), channel.getLocalDeviceId()) && !adapter.routesNativeArchive()
                    : adapter.supports(target.getType(), channel.getLocalDeviceId()))
                .findFirst().orElse(null);
            // Archive sessions require an adapter with an owned, channel-bound session.
            if (playback || source != null || target == DeviceAgreementEnum.ONVIF_IPC) {
                if (source == null || !validTransport(sdp)
                    || !rtpDestinations.permits(platformId, request.getRemoteAddress(), sdp.getAddress())
                    || !isRtpSsrc(sdp.getSsrc())) {
                    ResponseCmd.sendResponse(Response.NOT_ACCEPTABLE_HERE, ctx.getOriginalEvent(), ctx.getServerTransaction());
                    return;
                }
                if (sdp.getSessionType() == InviteSessionNameEnum.PLAY) {
                    startAdaptedLive(event, callId, cascadeChannelId, platformId, channel, sdp, source.acquire(channel));
                } else if (playback) {
                    var archive = archiveSources.stream().filter(it -> it.supports(target.getType())).findFirst().orElse(null);
                    if (archive == null && !source.routesNativeArchive()) {
                        ResponseCmd.sendResponse(Response.NOT_ACCEPTABLE_HERE, ctx.getOriginalEvent(), ctx.getServerTransaction());
                        return;
                    }
                    var window = parsePlaybackWindow(sdp);
                    try {
                        var range = parseArchiveWindow(window[0], window[1], java.time.Instant.now());
                        var options = archiveOptions(sdp, cascadeChannelId);
                        CascadeLiveSource.Stream archived;
                        if (!options.plainPlayback()) {
                            if (!source.routesNativeArchive()) throw new UnsupportedOperationException();
                            archived = source.acquireNativeArchive(channel, range.from(), range.to(), options);
                        } else {
                            archived = source.routesNativeArchive()
                                ? source.acquireNativeArchive(channel, range.from(), range.to())
                                : archive.acquire(channel, range.from(), range.to());
                        }
                        startAdaptedLive(event, callId, cascadeChannelId, platformId, channel, sdp, archived);
                        if (activeSessions.containsKey(callId)) {
                            // Controlled workers account for pauses, seeks and rate changes. They stop on
                            // completion and enforce a one-hour wall-clock ceiling independent of INFO.
                            var lifetime = archived.release() instanceof ArchiveControl ? java.time.Duration.ofHours(1)
                                : java.time.Duration.between(range.from(), range.to());
                            archiveExpiry.put(callId, System.nanoTime() + lifetime.plusSeconds(15).toNanos());
                        }
                    } catch (RuntimeException failure) {
                        log.warn("级联回放不可用: {}", failure.getClass().getSimpleName());
                        ResponseCmd.sendResponse(Response.NOT_ACCEPTABLE_HERE, ctx.getOriginalEvent(), ctx.getServerTransaction());
                    }
                } else {
                    ResponseCmd.sendResponse(Response.NOT_ACCEPTABLE_HERE, ctx.getOriginalEvent(), ctx.getServerTransaction());
                }
                return;
            }
            /* The remaining legacy lane is realtime only. */
            serverMediaCommand.inviteRealTimePlay(channel.getLocalDeviceId(), sdp.getAddress(),
                sdp.getPort() != null ? sdp.getPort() : 10000);

            /* 2. 调用 ZLM startSendRtp 推流给上级 */
            String ssrc = sdp.getSsrc() != null ? sdp.getSsrc() : "0";
            if (zlmConfig == null) {
                log.error("无 ZLM 配置: callId={}", callId);
                sendInviteError(event);
                return;
            }
            ZlmIntegrationConfig.ZlmServerConfig node = zlmConfig.getDefaultServer();
            if (node == null) {
                log.error("无可用 ZLM 节点: callId={}", callId);
                sendInviteError(event);
                return;
            }
            String zlmApp = "rtp";
            String zlmStream = channel.getLocalDeviceId() + "_" + channel.getLocalChannelId();
            StartSendRtpReq req = buildStartSendRtpReq(zlmApp, zlmStream, sdp, ssrc);
            StartSendRtpResult result = ZlmRestService.startSendRtp(node.getHostPort(), node.getSecret(), req);
            if (result == null || !"0".equals(result.getCode())) {
                log.error("ZLM startSendRtp 失败: callId={}, result={}", callId, result);
                sendInviteError(event);
                return;
            }
            activeSessions.put(callId, new MediaSession(ssrc, channel.getLocalDeviceId(), userId, playback));

            /* 3. 回包 200 OK（带本端发流 SDP，sendonly） */
            String localSendIp = hostOf(node.getHostPort());
            sendInviteOk(event, userId, localSendIp, result.getLocalPort(), ssrc, sdp);
            log.info("级联 INVITE 处理成功: callId={}, cascadeChannelId={}, playback={}", callId, cascadeChannelId, playback);

        } catch (Exception e) {
            log.warn("处理级联 INVITE 失败: callId={}, type={}", callId, e.getClass().getSimpleName());
            sendInviteError(event);
        } finally {
            if (claimed) pendingInvites.remove(callId);
        }
    }

    static CascadeLiveSource.ArchiveOptions archiveOptions(GbSessionDescription offer, String alias) {
        String uri = offer.getMediaUri();
        int type = 0;
        if (uri != null) {
            if (!uri.startsWith(alias + ":") || uri.length() != alias.length() + 2) {
                throw new IllegalArgumentException("Invalid archive target");
            }
            type = uri.charAt(uri.length() - 1) - '0';
        }
        String speed = offer.getDownloadSpeed();
        if (speed != null && !speed.matches("[1-9][0-9]{0,9}")) throw new IllegalArgumentException("Invalid download speed");
        return new CascadeLiveSource.ArchiveOptions(type, offer.getSessionType() == InviteSessionNameEnum.DOWNLOAD,
            speed == null ? null : Integer.valueOf(speed));
    }

    static boolean validTransport(GbSessionDescription offer) {
        Integer port = offer.getPort();
        if (port == null || port < 1 || port > 65535) return false;
        if (offer.getTransport() != TransportEnum.TCP) return port >= 1024 && offer.getTcpSetup() == null;
        // a=setup:active 使用占位端口 9；被动接收时必须有可连接的非特权端口。
        if ("active".equalsIgnoreCase(offer.getTcpSetup())) return port == 9 || port >= 1024;
        return port >= 1024 && "passive".equalsIgnoreCase(offer.getTcpSetup());
    }

    private void startAdaptedLive(ClientInviteEvent event, String callId, String channelId,
        String platformId, CascadeChannelDTO binding, GbSessionDescription sdp, CascadeLiveSource.Stream stream) {
        // Existing senders may omit leading zeroes; keep the numeric SSRC unchanged on RTP.
        String ssrc = String.format(java.util.Locale.ROOT, "%010d", Long.parseLong(sdp.getSsrc()));
        if (incoming.putIfAbsent(callId, stream) != null) {
            stream.release().run();
            return;
        }
        try {
            int port = sdp.getTransport() == TransportEnum.TCP
                ? CascadeRtpRelay.start(stream, sdp.getAddress(), sdp.getPort(), ssrc, sdp.getTcpSetup())
                : CascadeRtpRelay.start(stream, sdp.getAddress(), sdp.getPort(), ssrc);
            activeSessions.put(callId, new MediaSession(ssrc, binding.getLocalDeviceId(), channelId, false, platformId, binding.getLocalChannelId()));
            String mediaIp = java.net.URI.create(stream.host().contains("://") ? stream.host() : "http://" + stream.host()).getHost();
            mediaIp = CascadeLocalAddress.resolve(mediaIp, sipClient.getDomain(), sdp.getAddress());
            sendInviteOk(event, channelId, mediaIp, Integer.toString(port), ssrc, sdp);
            bindUpperDialog(callId, event);
        } catch (RuntimeException ex) {
            incoming.remove(callId, stream);
            activeSessions.remove(callId);
            releaseAdapted(stream, ssrc);
            throw ex;
        }
    }

    CascadeLiveSource.Stream archiveForControl(String callId, String platformId, CascadeChannelDTO bind) {
        var session = activeSessions.get(callId);
        if (session == null || cascadeChannelManager.forwardingTarget(bind) == null
            || !java.util.Objects.equals(platformId, session.upperPlatformId)
            || !java.util.Objects.equals(bind.getCascadeChannelId(), session.upperUserId)
            || !java.util.Objects.equals(bind.getLocalDeviceId(), session.localDeviceId)
            || !java.util.Objects.equals(bind.getLocalChannelId(), session.localChannelId)) return null;
        var stream = incoming.get(callId);
        if (stream == null) return null;
        if (stream.archiveCallId() == null) {
            var deadline = archiveExpiry.get(callId);
            if (deadline == null || stream.release() instanceof ArchiveControl handle
                && (!handle.active() || System.nanoTime() - deadline >= 0)) return null;
        }
        return stream;
    }

    private void releaseAdapted(CascadeLiveSource.Stream stream, String ssrc) {
        try {
            if (stream.release() instanceof ArchiveControl handle) handle.cancel();
            CascadeRtpRelay.stop(stream, ssrc);
        } catch (RuntimeException ignored) {
            log.debug("Cascade RTP already stopped or unavailable");
        } finally {
            try { stream.release().run(); }
            catch (RuntimeException ignored) { log.warn("Cascade source release deferred to its lease expiry"); }
        }
    }

    @EventListener
    @Async("sipNotifierExecutor")
    public void onBye(ClientByeEvent event) {
        finish(event.getCallId());
    }

    void finishArchive(String callId, CascadeLiveSource.Stream expected) {
        if (expected != null) finish(callId, expected);
    }

    private void finish(String callId) {
        finish(callId, null);
    }

    private void finish(String callId, CascadeLiveSource.Stream expected) {
        MediaSession session = activeSessions.get(callId);
        // TEARDOWN 的异步应答可能在 BYE 后才到，不能回收同一 Call-ID 下的新资源。
        if (session == null || expected != null && incoming.get(callId) != expected
            || !activeSessions.remove(callId, session)) return;
        archiveExpiry.remove(callId);
        try {
            CascadeLiveSource.Stream stream = incoming.remove(callId);
            if (stream != null) {
                releaseAdapted(stream, session.ssrc);
                return;
            }
            if (zlmConfig != null) {
                ZlmIntegrationConfig.ZlmServerConfig node = zlmConfig.getDefaultServer();
                if (node != null) {
                    CloseSendRtpReq req = new CloseSendRtpReq();
                    req.setSsrc(session.ssrc);
                    ZlmRestService.stopSendRtp(node.getHostPort(), node.getSecret(), req);
                }
            }
            log.info("级联 BYE 处理成功: callId={}", callId);
        } catch (Exception e) {
            log.error("处理级联 BYE 失败: callId={}", callId, e);
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void expireAdaptedArchiveCalls() {
        long now = System.nanoTime();
        archiveExpiry.forEach((call, deadline) -> {
            var stream = incoming.get(call);
            boolean ended = stream != null && stream.release() instanceof ArchiveControl handle && !handle.active();
            if ((!ended && now - deadline <= 0) || !archiveExpiry.remove(call, deadline)) return;
            finishArchive(call, stream);
        });
    }

    static CascadeArchiveSource.Window parseArchiveWindow(String start, String end, java.time.Instant now) {
        long a = Long.parseLong(start);
        long b = Long.parseLong(end);
        final long ntpOffset = 2208988800L;
        final long archiveFloor = 946684800L; // 2000-01-01T00:00Z, supported archive date range.
        long future = now.plusSeconds(30).getEpochSecond();
        // 新报文使用 Unix 秒，同时接收旧版 SDK 生成的 NTP 时间窗。
        // Match both endpoints using one epoch, and reject mixed/out-of-window encodings.
        boolean unix = a >= archiveFloor && b <= future && a < b;
        boolean ntp = a >= ntpOffset + archiveFloor && b <= ntpOffset + future && a < b;
        if (unix == ntp || b - a > 3600) throw new IllegalArgumentException("Invalid archive time window");
        long offset = ntp ? ntpOffset : 0;
        return new CascadeArchiveSource.Window(java.time.Instant.ofEpochSecond(a-offset),
            java.time.Instant.ofEpochSecond(b-offset));
    }

    /**
     * 上级在回放会话内发 INFO（RTSP 风格 PLAY/PAUSE/SCALE/拖动）→ 透传真实设备。
     * <p>
     * {@link ClientInfoEvent#getUserId()} 为 To 头 userId（上级寻址的级联通道编码），按此反查活跃回放会话取真实设备。
     */
    @EventListener
    @Async("sipNotifierExecutor")
    public void onInfo(ClientInfoEvent event) {
        String userId = event.getUserId();
        ManSrtspRequest rtsp = event.getParsed();
        if (rtsp == null) {
            log.debug("INFO 无 MANSRTSP 解析体，忽略: userId={}", userId);
            return;
        }
        MediaSession session = findPlaybackSessionByUserId(userId);
        if (session == null) {
            log.warn("回放控制找不到活跃会话: userId={}", userId);
            return;
        }
        String localDeviceId = session.localDeviceId;
        String method = rtsp.getMethod() == null ? "" : rtsp.getMethod().toUpperCase();
        try {
            switch (method) {
                case "PAUSE":
                    serverMediaCommand.controlPlayBack(localDeviceId, PlayActionEnums.PLAY_RESUME);
                    log.info("回放控制透传: PAUSE → localDevice={}", localDeviceId);
                    break;
                case "PLAY":
                    if (rtsp.getScale() != null) {
                        serverMediaCommand.controlPlayBack(localDeviceId, PlayActionEnums.PLAY_SPEED, rtsp.getScale());
                        log.info("回放控制透传: SCALE={} → localDevice={}", rtsp.getScale(), localDeviceId);
                    } else if (StringUtils.isNotBlank(rtsp.getRange())) {
                        Long seek = parseRangeSeconds(rtsp.getRange());
                        if (seek != null) {
                            serverMediaCommand.controlPlayBack(localDeviceId, PlayActionEnums.PLAY_RANGE, seek);
                            log.info("回放控制透传: SEEK={}s → localDevice={}", seek, localDeviceId);
                        } else {
                            serverMediaCommand.controlPlayBack(localDeviceId, PlayActionEnums.PLAY_NOW);
                            log.info("回放控制透传: PLAY(Range 无法解析,降级恢复) → localDevice={}", localDeviceId);
                        }
                    } else {
                        serverMediaCommand.controlPlayBack(localDeviceId, PlayActionEnums.PLAY_NOW);
                        log.info("回放控制透传: PLAY(恢复) → localDevice={}", localDeviceId);
                    }
                    break;
                default:
                    log.warn("回放控制未知 RTSP 方法: method={}, userId={}", method, userId);
            }
        } catch (Exception e) {
            log.error("回放控制透传失败: userId={}, method={}", userId, method, e);
        }
    }

    private MediaSession findPlaybackSessionByUserId(String userId) {
        if (userId == null) {
            return null;
        }
        return activeSessions.values().stream()
            .filter(s -> s.playback && userId.equals(s.upperUserId))
            .findFirst()
            .orElse(null);
    }

    /**
     * 解析 RTSP Range 头（{@code npt=10-} / {@code npt=10.5-30}）的起始秒数。
     */
    public static Long parseRangeSeconds(String range) {
        if (StringUtils.isBlank(range)) {
            return null;
        }
        try {
            String v = range.trim();
            int eq = v.indexOf('=');
            if (eq >= 0) {
                v = v.substring(eq + 1);
            }
            int dash = v.indexOf('-');
            if (dash >= 0) {
                v = v.substring(0, dash);
            }
            v = v.trim();
            if (v.isEmpty()) {
                return null;
            }
            return (long) Double.parseDouble(v);
        } catch (Exception e) {
            return null;
        }
    }

    /** 触发向真实设备的拉流（实时 / 回放）。 */
    private StartSendRtpReq buildStartSendRtpReq(String app, String stream,
        GbSessionDescription sdp, String ssrc) {
        StartSendRtpReq req = new StartSendRtpReq();
        req.setApp(app);
        req.setStream(stream);
        req.setDstUrl(sdp.getAddress());
        req.setDstPort(sdp.getPort() != null ? sdp.getPort() : 10000);
        req.setSsrc(parseSsrc(ssrc));
        req.setUdp(sdp.getTransport() == null || !sdp.getTransport().name().contains("TCP"));
        req.setUsePs(1);
        return req;
    }

    /**
     * 回 200 OK 带本端发流 SDP（sendonly）。实时用 {@link InviteResponseEntity#getAckPlayBody}，
     * 回放用 {@code getAckPlayBackBody}（携带回放时间窗）。
     */
    private void sendInviteOk(ClientInviteEvent event, String userId, String sendIp, String sendPort,
        String ssrc, GbSessionDescription upSdp) {
        SipTransactionRegistry.TransactionContextInfo ctx =
            SipTransactionRegistry.getContext(event.getTransactionContextKey());
        if (ctx == null) {
            log.warn("事务上下文已失效: key={}", event.getTransactionContextKey());
            return;
        }
        int port = parsePort(sendPort);
        String safeSsrc = StringUtils.defaultIfBlank(ssrc, "0");
        String[] window = isPlayback(upSdp) ? parsePlaybackWindow(upSdp) : new String[]{"0", "0"};
        String sdpBody = InviteResponseEntity.getAckBody(
            isPlayback(upSdp) ? upSdp.getSessionType() : InviteSessionNameEnum.PLAY, userId, sendIp, port,
            parseGbTime(window[0]), parseGbTime(window[1]), safeSsrc, upSdp.getTcpSetup()).toString();
        if (sipClient == null) throw new IllegalStateException("SIP client endpoint is unavailable");
        var request = (SIPRequest) ctx.getOriginalEvent().getRequest();
        String endpoint = inviteAuthorization.contactEndpoint(request, sipClient.getDomain(), sipClient.getPort());
        var contact = SipRequestUtils.createContactHeader(userId, endpoint);
        ResponseCmd.response(Response.OK).requestEvent(ctx.getOriginalEvent())
            .serverTransaction(ctx.getServerTransaction())
            .content(sdpBody).contentType(ContentTypeEnum.APPLICATION_SDP.getContentTypeHeader())
            .header(contact).send();
    }

    private void bindUpperDialog(String callId, ClientInviteEvent event) {
        var ctx = SipTransactionRegistry.getContext(event.getTransactionContextKey());
        Dialog dialog = ctx == null ? null : ctx.getServerTransaction() == null
            ? ctx.getOriginalEvent().getDialog() : ctx.getServerTransaction().getDialog();
        if (dialog == null) return;
        DialogRegistry.register(callId, dialog);
        MediaSession session = activeSessions.get(callId);
        if (session != null) session.upperDialog = dialog;
    }

    /**
     * Consume a lower-device MediaStatus=121 only when it belongs to an active archive stream.
     * The generic server MESSAGE path cannot identify a channel ID as a registered device, so
     * this narrow interceptor performs the cascade binding and source-endpoint checks first.
     */
    @Override
    public boolean intercept(RequestEvent event, ServerTransaction serverTransaction, byte[] body) {
        if (!(event.getRequest() instanceof SIPRequest request) || !Request.MESSAGE.equals(request.getMethod())
            || body == null || body.length > 4096) return false;
        String xml;
        try {
            xml = new String(body, java.nio.charset.StandardCharsets.UTF_8);
            if (!"Notify".equals(XmlUtils.getRootType(xml)) || !"MediaStatus".equals(XmlUtils.getCmdType(xml))) return false;
            MediaStatusNotify notify = (MediaStatusNotify) XmlUtils.parseObj(xml, MediaStatusNotify.class);
            if (notify == null || !"121".equals(notify.getNotifyType())) return false;
            String callId = request.getCallIdHeader() == null ? null : request.getCallIdHeader().getCallId();
            if (callId == null) return false;
            var match = incoming.entrySet().stream()
                .filter(e -> e.getValue() != null && callId.equals(e.getValue().archiveCallId()))
                .findFirst().orElse(null);
            if (match == null) return false;
            MediaSession session = activeSessions.get(match.getKey());
            if (session == null || !session.archiveEndSent.compareAndSet(false, true)) {
                if (session != null) ResponseCmd.sendResponse(Response.OK, "OK", event, serverTransaction);
                return session != null;
            }
            String from = SipUtils.getUserIdFromFromHeader(request);
            String to = SipUtils.getUserIdFromToHeader(request);
            if (!java.util.Set.of(session.localDeviceId, session.localChannelId).contains(from)
                || !java.util.Objects.equals(session.localChannelId, notify.getDeviceId())
                || !java.util.Objects.equals(sipServer.getServerId(), to)
                || !archiveBindingMatches(session) || !sourceMatches(request, session)) {
                session.archiveEndSent.set(false);
                return false;
            }
            ResponseCmd.sendResponse(Response.OK, "OK", event, serverTransaction);
            sendArchiveEnd(session);
            finishArchive(match.getKey(), match.getValue());
            return true;
        } catch (Exception ex) {
            log.warn("忽略未匹配的 MediaStatus=121: {}", ex.getClass().getSimpleName());
            return false;
        }
    }

    private boolean archiveBindingMatches(MediaSession session) {
        CascadeChannelDTO binding = cascadeChannelManager.findBindingForActiveUpper(
            session.upperPlatformId, session.upperUserId);
        return binding != null && java.util.Objects.equals(binding.getLocalDeviceId(), session.localDeviceId)
            && java.util.Objects.equals(binding.getLocalChannelId(), session.localChannelId)
            && cascadeChannelManager.forwardingTarget(binding) != null;
    }

    private boolean sourceMatches(SIPRequest request, MediaSession session) {
        DeviceDTO device = deviceManager.getDtoByDeviceId(session.localDeviceId);
        if (device == null || device.getStatus() == null || device.getStatus() != 1) return false;
        if (!(request.getMessageChannel() instanceof MessageChannel)) return false;
        MessageChannel channel = (MessageChannel) request.getMessageChannel();
        String source = channel.getPeerPacketSourceAddress() == null ? channel.getPeerAddress()
            : channel.getPeerPacketSourceAddress().getHostAddress();
        int port = "TCP".equalsIgnoreCase(channel.getTransport()) ? channel.getPeerPort()
            : channel.getPeerPacketSourcePort();
        return java.util.Objects.equals(normalize(source), normalize(device.getIp()))
            && port == (device.getPort() == null ? -1 : device.getPort())
            && (device.getExtendInfo() == null || StringUtils.isBlank(device.getExtendInfo().getTransport())
                || device.getExtendInfo().getTransport().equalsIgnoreCase(channel.getTransport()));
    }

    private String normalize(String ip) {
        if (ip == null) return null;
        return ip.startsWith("::ffff:") ? ip.substring(7) : ip;
    }

    private void sendArchiveEnd(MediaSession session) throws Exception {
        Dialog dialog = session.upperDialog;
        if (!(dialog instanceof DialogExt ext) || dialog.getState() != DialogState.CONFIRMED) return;
        Request request = dialog.createRequest(Request.MESSAGE);
        String sn = Long.toString(System.currentTimeMillis() % 1_000_000);
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<Notify><CmdType>MediaStatus</CmdType><SN>" + sn + "</SN><DeviceID>"
            + session.upperUserId + "</DeviceID><NotifyType>121</NotifyType></Notify>";
        request.setContent(xml, ContentTypeEnum.APPLICATION_XML.getContentTypeHeader());
        ClientTransaction transaction = ext.getSipProvider().getNewClientTransaction(request);
        dialog.sendRequest(transaction);
    }

    private void sendInviteError(ClientInviteEvent event) {
        SipTransactionRegistry.TransactionContextInfo ctx =
            SipTransactionRegistry.getContext(event.getTransactionContextKey());
        if (ctx != null) {
            ResponseCmd.sendResponse(Response.SERVER_INTERNAL_ERROR,
                ctx.getOriginalEvent(), ctx.getServerTransaction());
        }
    }

    /** SDP s= 行：Playback / Download 视为回放，Play 为实时。 */
    private boolean isPlayback(GbSessionDescription sdp) {
        InviteSessionNameEnum type = sdp.getSessionType();
        if (type == null) {
            return false;
        }
        return type == InviteSessionNameEnum.PLAY_BACK || type == InviteSessionNameEnum.DOWNLOAD;
    }

    /** 回放时间窗：取 SDP t= 行 [start, stop]（GB28181 用 Unix 秒，直接读原始 t= 行避免 NTP 偏移）。 */
    private String[] parsePlaybackWindow(GbSessionDescription sdp) {
        String start = "0";
        String stop = "0";
        try {
            String raw = sdp.getBaseSdb() != null ? sdp.getBaseSdb().toString() : "";
            for (String line : raw.split("\\r?\\n")) {
                String l = line.trim();
                if (l.startsWith("t=")) {
                    String[] parts = l.substring(2).trim().split("\\s+");
                    if (parts.length >= 2) {
                        start = parts[0];
                        stop = parts[1];
                    }
                    break;
                }
            }
        } catch (Exception e) {
            log.warn("解析回放时间窗失败，回退 0/0: {}", e.getMessage());
        }
        return new String[] {start, stop};
    }

    /** 从 host:port 提取 host。 */
    private String hostOf(String hostPort) {
        if (StringUtils.isBlank(hostPort)) {
            return hostPort;
        }
        int idx = hostPort.lastIndexOf(':');
        return idx > 0 ? hostPort.substring(0, idx) : hostPort;
    }

    static boolean isRtpSsrc(String ssrc) {
        if (ssrc == null || !ssrc.matches("[0-9]{1,10}")) return false;
        long value = Long.parseLong(ssrc);
        return value > 0 && value <= 0xffff_ffffL;
    }

    private int parseSsrc(String ssrc) {
        try {
            return Integer.parseInt(ssrc);
        } catch (Exception e) {
            return 0;
        }
    }

    private int parsePort(String port) {
        try {
            return Integer.parseInt(port);
        } catch (Exception e) {
            return 0;
        }
    }

    private long parseGbTime(String t) {
        try {
            return Long.parseLong(t);
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 媒体会话上下文。 */
    static class MediaSession {
        final String  ssrc;
        final String  localDeviceId;
        final String  upperUserId;
        final boolean playback;
        final String upperPlatformId;
        final String localChannelId;
        volatile Dialog upperDialog;
        final AtomicBoolean archiveEndSent = new AtomicBoolean();

        MediaSession(String ssrc, String localDeviceId, String upperUserId, boolean playback,
                     String upperPlatformId, String localChannelId) {
            this.ssrc = ssrc;
            this.localDeviceId = localDeviceId;
            this.upperUserId = upperUserId;
            this.playback = playback;
            this.upperPlatformId = upperPlatformId;
            this.localChannelId = localChannelId;
        }

        MediaSession(String ssrc, String localDeviceId, String upperUserId, boolean playback) {
            this(ssrc, localDeviceId, upperUserId, playback, null, null);
        }
    }
}
