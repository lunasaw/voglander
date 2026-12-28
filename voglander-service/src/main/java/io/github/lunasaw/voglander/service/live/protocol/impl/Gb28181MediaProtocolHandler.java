package io.github.lunasaw.voglander.service.live.protocol.impl;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.luna.common.dto.ResultDTO;

import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.voglander.common.enums.DeviceProtocolEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.ZlmRtpListeners;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishContext;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaTerminateContext;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.MediaData;
import io.github.lunasaw.zlm.entity.MediaPlayer;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerResult;
import io.github.lunasaw.zlm.entity.rtp.RtpInfoResult;
import lombok.extern.slf4j.Slf4j;

/**
 * GB28181 媒体协议处理器（PROTOCOL-S5）。
 * <p>
 * "设备推 RTP" 模型：建流 = 解析媒体 IP + {@code openRtpServer}（开收流端口）+ 发 INVITE（设备据此推流，
 * 标准寻址到通道，返回真实 SIP Call-ID）；终止 = {@code closeRtpServer} + {@code sendBye}。
 * 这些逻辑由 {@code MediaPlayServiceImpl} 迁入，编排层不再直接依赖 GB28181 命令与 RTP 细节。
 * </p>
 *
 * @author luna
 */
@Slf4j
@Component
public class Gb28181MediaProtocolHandler implements MediaProtocolHandler.SourceReadiness,
        MediaProtocolHandler.EstablishmentRecovery {

    private static final String RTP_APP = "rtp";
    private static final String DEFAULT_VHOST = "__defaultVhost__";
    private static final int RTP_PUSH_ORIGIN_TYPE = 3;

    @Autowired
    private ZlmRtpListeners rtpListeners;
    @Autowired(required = false)
    private io.github.lunasaw.voglander.service.cascade.ManagedMediaService managed;
    @Autowired
    private VoglanderServerMediaCommand voglanderServerMediaCommand;
    @Autowired
    private io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand archive;
    @org.springframework.beans.factory.annotation.Value("${voglander.media.sdp-ip:}")
    private String advertisedMediaIp;

    @Autowired
    private MediaNodeManager            mediaNodeManager;

    @Override
    public Set<Integer> supportProtocols() {
        return Set.of(DeviceProtocolEnum.GB28181.getType());
    }

    @Override
    public boolean supportsPlayback() {
        return true;
    }

    @Override
    public MediaEstablishResult establish(MediaEstablishContext ctx) {
        ZlmNode node = ctx.getNode();
        String streamId = ctx.getStreamId();

        // 1. 解析下发给设备的媒体 IP（NAT 环境可由 tb_media_node.extend.mediaIp 覆盖）
        String sdpIp = resolveMediaIp(node, ctx.isPreferNodeAddress());

        if (managed != null && managed.sends(ctx.getDeviceId(), ctx.getChannelId())) {
            return managed.establish(ctx, sdpIp, () -> isReceiverEmpty(ctx));
        }

        // 2. 开 RTP 接收端口
        OpenRtpServerReq rtpReq = new OpenRtpServerReq();
        rtpReq.setPort(0);
        rtpReq.setTcpMode(toTcpMode(ctx.getStreamMode()));
        rtpReq.setStreamId(streamId);
        OpenRtpServerResult rtpResult = ZlmRestService.openRtpServer(node.getHost(), node.getSecret(), rtpReq);
        if (rtpResult != null && rtpResult.getCode() != null && !"0".equals(rtpResult.getCode())) {
            if (ctx.getRtpOpenRejected() != null) ctx.getRtpOpenRejected().run();
            return MediaEstablishResult.failure("openRtpServer 失败");
        }
        if (rtpResult == null || !"0".equals(rtpResult.getCode()) || rtpResult.getPort() == null) {
            return MediaEstablishResult.failure("openRtpServer 失败");
        }
        int rtpPort = Integer.parseInt(rtpResult.getPort());
        if (ctx.getRtpPortOpened() != null) {
            ctx.getRtpPortOpened().accept(rtpPort);
        }
        // A recycled port may have the same socket tuple as before. Require an empty receiver and
        // no published media after opening it and before asking the device to send this attempt's RTP.
        if (!isReceiverEmpty(ctx)) {
            return MediaEstablishResult.failure("openRtpServer 失败");
        }

        if (ctx.getInviteRequested() != null) ctx.getInviteRequested().run();
        if (ctx.isPlayback()) {
            StreamModeEnum mode = toStreamModeEnum(ctx.getStreamMode());
            String callId = ctx.getArchiveOptions() == null
                ? archive.invite(ctx.getDeviceId(), ctx.getChannelId(), sdpIp, rtpPort, mode,
                    ctx.getPlaybackStart(), ctx.getPlaybackEnd())
                : archive.invite(ctx.getDeviceId(), ctx.getChannelId(), sdpIp, rtpPort, mode,
                    ctx.getPlaybackStart(), ctx.getPlaybackEnd(), ctx.getArchiveOptions());
            return MediaEstablishResult.success(callId, sdpIp, rtpPort);
        }

        // 3. 发 INVITE（GB28181 标准：寻址到通道；同步返回真实 SIP Call-ID）
        ResultDTO<String> inviteResult = voglanderServerMediaCommand.inviteRealTimePlayWithCallId(
            ctx.getDeviceId(), ctx.getChannelId(), sdpIp, rtpPort, toStreamModeEnum(ctx.getStreamMode()));
        if (inviteResult == null || !inviteResult.isSuccess()) {
            return MediaEstablishResult.failure("INVITE 下发失败");
        }
        return MediaEstablishResult.success(inviteResult.getData(), sdpIp, rtpPort);
    }

    private boolean isReceiverEmpty(MediaEstablishContext ctx) {
        try {
            RtpInfoResult rtp = getRtpInfo(ctx);
            ServerResponse<List<MediaData>> media = getPublishedMedia(ctx);
            return rtp != null && rtp.getCode() == 0 && !rtp.isExist()
                && media != null && Integer.valueOf(0).equals(media.getCode())
                && (media.getData() == null || media.getData().isEmpty());
        } catch (RuntimeException e) {
            log.debug("未能核实 RTP 接收端为空, streamId={}", ctx.getStreamId(), e);
            return false;
        }
    }

    @Override
    public boolean isSourceReady(MediaEstablishContext ctx, MediaEstablishResult result) {
        try {
            RtpInfoResult rtp = getRtpInfo(ctx);
            if (rtp == null || rtp.getCode() != 0 || !rtp.isExist()
                || rtp.getLocalPort() != result.getRtpPort() || rtp.getPeerPort() <= 0) {
                return false;
            }
            ServerResponse<List<MediaData>> published = getPublishedMedia(ctx);
            return published != null && Integer.valueOf(0).equals(published.getCode()) && published.getData() != null
                && published.getData().stream().anyMatch(media -> matchesReceiver(ctx.getStreamId(), media, rtp));
        } catch (RuntimeException e) {
            log.debug("未能核实本次 RTP 发布, streamId={}", ctx.getStreamId(), e);
            return false;
        }
    }

    private RtpInfoResult getRtpInfo(MediaEstablishContext ctx) {
        ZlmNode node = ctx.getNode();
        return ZlmRestService.getRtpInfo(node.getHost(), node.getSecret(), ctx.getStreamId());
    }

    private ServerResponse<List<MediaData>> getPublishedMedia(MediaEstablishContext ctx) {
        ZlmNode node = ctx.getNode();
        MediaReq req = new MediaReq();
        req.setVhost(DEFAULT_VHOST);
        req.setApp(RTP_APP);
        req.setStream(ctx.getStreamId());
        return ZlmRestService.getMediaList(node.getHost(), node.getSecret(), req);
    }

    private boolean matchesReceiver(String streamId, MediaData media, RtpInfoResult rtp) {
        MediaPlayer socket = media.getOriginSock();
        return media.getOriginType() == RTP_PUSH_ORIGIN_TYPE && streamId.equals(media.getStream())
            && RTP_APP.equals(media.getApp()) && DEFAULT_VHOST.equals(media.getVhost()) && socket != null
            && socket.getLocalPort() == rtp.getLocalPort() && socket.getPeerPort() == rtp.getPeerPort()
            && Objects.equals(socket.getLocalIp(), rtp.getLocalIp()) && Objects.equals(socket.getPeerIp(), rtp.getPeerIp());
    }

    @Override
    public RtpClose closeEstablishmentRtp(MediaTerminateContext ctx, Integer expectedPort) {
        if (managed != null) {
            var closed = managed.closeReceiver(ctx.getStreamId());
            if (closed.isPresent()) return closed.get() ? RtpClose.CONFIRMED : RtpClose.UNKNOWN;
        }
        if (expectedPort == null || expectedPort <= 0) return RtpClose.UNKNOWN;
        if (ctx.getNode() == null) return RtpClose.REJECTED;
        String host = ctx.getNode().getHost();
        String secret = ctx.getNode().getSecret();
        // The receiving server can exist before getRtpInfo sees any packets.
        var listeners = readRtpListeners(host, secret);
        if (listeners == null) return RtpClose.REJECTED;
        Integer port = listeners.get(ctx.getStreamId());
        if (port == null) return confirmGone(host, secret, ctx.getStreamId());
        if (!expectedPort.equals(port)) return RtpClose.REJECTED;
        var result = ZlmRestService.closeRtpServer(host, secret, ctx.getStreamId());
        if (result == null || result.getCode() == null) return RtpClose.UNKNOWN;
        if (!"0".equals(result.getCode())) return RtpClose.REJECTED;
        if ("1".equals(result.getHit())) return RtpClose.CONFIRMED;
        // A successful response without a hit is useful only with authoritative listener readback.
        return confirmGone(host, secret, ctx.getStreamId());
    }

    private RtpClose confirmGone(String host, String secret, String streamId) {
        var listeners = readRtpListeners(host, secret);
        if (listeners == null || listeners.containsKey(streamId)) {
            return RtpClose.REJECTED;
        }
        var req = new io.github.lunasaw.zlm.entity.req.MediaReq();
        req.setApp(io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.ZLM_APP);
        req.setSchema("rtsp");
        req.setVhost("__defaultVhost__");
        req.setStream(streamId);
        var online = ZlmRestService.isMediaOnline(host, secret, req);
        return online != null && Integer.valueOf(0).equals(online.getCode()) && Boolean.FALSE.equals(online.getOnline())
            ? RtpClose.CONFIRMED : RtpClose.REJECTED;
    }

    private Map<String, Integer> readRtpListeners(String host, String secret) {
        try {
            return rtpListeners.read(host, secret);
        } catch (RuntimeException failure) {
            log.warn("无法确认建流补偿的 RTP 监听端口", failure);
            return null;
        }
    }

    @Override
    public boolean canEndEstablishmentDialog(String callId) {
        var dialog = io.github.lunasaw.sip.common.transmit.DialogRegistry.get(callId);
        return dialog != null && javax.sip.DialogState.CONFIRMED.equals(dialog.getState());
    }

    @Override
    public void endEstablishmentDialog(String callId) {
        // The command result only acknowledges dispatch. The matched final SIP response confirms closure.
        voglanderServerMediaCommand.sendBye(callId);
    }

    @Override
    public void terminate(MediaTerminateContext ctx) {
        // 1. 关闭收流端口（按会话所在节点；无节点则跳过）
        var managedStop = managed == null ? java.util.Optional.<Boolean>empty() : managed.closeReceiver(ctx.getStreamId());
        if (managedStop.isPresent() && !managedStop.get()) {
            log.warn("Managed RTP close unconfirmed, retaining stop intent for recovery");
        }
        if (managedStop.isEmpty() && ctx.getNode() != null) {
            try {
                ZlmRestService.closeRtpServer(ctx.getNode().getHost(), ctx.getNode().getSecret(), ctx.getStreamId());
            } catch (Exception e) {
                log.warn("[gb28181.terminate] closeRtpServer 失败, streamId={}: {}", ctx.getStreamId(), e.getMessage());
            }
        }
        // 2. 发 BYE（平台作为 UAC 主动结束对话；无 callId 则跳过）
        if (ctx.getCallId() != null && !ctx.getCallId().isBlank()) {
            try {
                ResultDTO<Void> result = voglanderServerMediaCommand.sendBye(ctx.getCallId());
                if (result != null && !result.isSuccess()) {
                    log.warn("[gb28181.terminate] sendBye 失败, callId={}, msg={}", ctx.getCallId(), result.getMessage());
                }
            } catch (IllegalStateException e) {
                /* SIP 协议：early dialog（INVITE 已发但未收到 200 OK）阶段不能发 BYE，应发 CANCEL。
                 * 但当前框架未暴露 CANCEL 接口，且 INVITE 超时后设备端会自动释放事务，无需平台侧主动取消。
                 * 底层 SipSender 已检测该违规并抛出 IllegalStateException，此处捕获并降级为 WARN。 */
                String msg = e.getMessage();
                if (msg != null && (msg.contains("dialog not confirmed") || msg.contains("早 dialog 阶段"))) {
                    log.warn("[gb28181.terminate] dialog 未确认（early 阶段），跳过 BYE, callId={}", ctx.getCallId());
                } else {
                    log.warn("[gb28181.terminate] sendBye 异常, callId={}: {}", ctx.getCallId(), msg, e);
                }
            } catch (Exception e) {
                log.warn("[gb28181.terminate] sendBye 失败, callId={}: {}", ctx.getCallId(), e.getMessage());
            }
        }
    }

    // ================================
    // 私有辅助（由 MediaPlayServiceImpl 迁入）
    // ================================

    /**
     * 解析下发给设备的媒体 IP：优先 tb_media_node.extend.mediaIp（NAT 覆盖），否则由节点 host 提取 IP。
     */
    private String resolveMediaIp(ZlmNode node, boolean preferNodeAddress) {
        if (!preferNodeAddress && advertisedMediaIp != null && !advertisedMediaIp.isBlank()) {
            return advertisedMediaIp;
        }
        MediaNodeDTO mediaNode = null;
        try {
            mediaNode = mediaNodeManager.getDTOByServerId(node.getServerId());
        } catch (Exception ignored) {
        }
        if (mediaNode != null) {
            if (mediaNode.getExtend() != null && !mediaNode.getExtend().isBlank()) {
                try {
                    JSONObject ext = JSON.parseObject(mediaNode.getExtend());
                    String mediaIp = ext.getString("mediaIp");
                    if (mediaIp != null && !mediaIp.isBlank()) {
                        return mediaIp;
                    }
                } catch (Exception ignored) {
                }
            }
            if (mediaNode.getHost() != null && !mediaNode.getHost().isBlank()) {
                return stripHostToIp(mediaNode.getHost());
            }
        }
        return stripHostToIp(node.getHost());
    }

    /**
     * 从形如 http://1.2.3.4:9092 / 1.2.3.4:9092 / 1.2.3.4 的串中提取主机 IP。
     */
    private String stripHostToIp(String host) {
        if (host == null) {
            return null;
        }
        String h = host;
        int scheme = h.indexOf("://");
        if (scheme >= 0) {
            h = h.substring(scheme + 3);
        }
        int slash = h.indexOf('/');
        if (slash >= 0) {
            h = h.substring(0, slash);
        }
        int colon = h.lastIndexOf(':');
        if (colon >= 0) {
            h = h.substring(0, colon);
        }
        return h;
    }

    private int toTcpMode(String streamMode) {
        if (streamMode == null) {
            return 0;
        }
        String m = streamMode.toUpperCase().replace('-', '_');
        switch (m) {
            case "TCP_PASSIVE":
                return 1;
            case "TCP_ACTIVE":
                return 2;
            default:
                return 0;
        }
    }

    private StreamModeEnum toStreamModeEnum(String streamMode) {
        if (streamMode == null) {
            return StreamModeEnum.UDP;
        }
        String m = streamMode.toUpperCase().replace('-', '_');
        switch (m) {
            case "TCP_PASSIVE":
                return StreamModeEnum.TCP_PASSIVE;
            case "TCP_ACTIVE":
                return StreamModeEnum.TCP_ACTIVE;
            default:
                return StreamModeEnum.UDP;
        }
    }
}
