package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import gov.nist.javax.sip.stack.MessageChannel;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.RegisterStatus;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import java.net.InetAddress;
import java.util.Map;
import java.util.Objects;
import javax.sip.address.SipURI;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Matches the configured upper platform and its SIP peer before resolving an enabled channel binding. */
@Component
@ConfigurationProperties(prefix = "gateway.cascade")
@RequiredArgsConstructor
public class CascadeInviteAuthorization {
    private final CascadePlatformManager platforms;
    private final CascadeChannelManager channels;

    @Autowired @Lazy
    private CascadeClientScheduler scheduler;

    @Getter
    @Setter
    private Map<String, UdpInboundEndpoint> udpInboundEndpoints = Map.of();

    public record UdpInboundEndpoint(String ip, Integer port) {}

    public boolean knownUpper(SIPRequest request) {
        return platforms.getByPlatformId(SipUtils.getUserIdFromFromHeader(request)) != null;
    }

    String contactEndpoint(SIPRequest request, String domain, int port) {
        String upper = SipUtils.getUserIdFromFromHeader(request);
        var platform = platforms.getByPlatformId(upper);
        if (!matchesPeer(request, upper, platform, true)) {
            throw new IllegalStateException("Cascade endpoint is no longer active");
        }
        String ip = CascadeLocalAddress.resolve(platform.getLocalIp(), domain, platform.getPlatformIp());
        return ip + ":" + (platform.getLocalPort() == null ? port : platform.getLocalPort());
    }

    static boolean activeUpper(CascadePlatformDTO platform) {
        return CascadePlatformManager.isActiveUpper(platform);
    }

    DeviceAgreementEnum forwardingTarget(CascadeChannelDTO channel) {
        return channels.forwardingTarget(channel);
    }

    /** 在 SDK 应答并分派事件之前，必须同时匹配上级、来源、本端身份和请求的资源。 */
    public boolean permitsMessage(SIPRequest request, CascadePlatformDTO platform) {
        String upper = SipUtils.getUserIdFromFromHeader(request);
        if (upper == null || !upper.equals(platform.getPlatformId()) || !Integer.valueOf(1).equals(platform.getEnabled())
            || !matchesEndpoint(request, upper, platform, true)) return false;
        if (!activeUpper(platform)) {
            if (!Integer.valueOf(RegisterStatus.REGISTERING).equals(platform.getRegisterStatus())
                || scheduler == null || !scheduler.awaitRegistration(platform)) return false;
            var confirmed = platforms.getByPlatformId(upper);
            if (!activeUpper(confirmed) || !Objects.equals(confirmed.getId(), platform.getId())
                || !matchesEndpoint(request, upper, confirmed, true)) return false;
            platform = confirmed;
        }
        String to = SipUtils.getUserIdFromToHeader(request);
        if (!(request.getRequestURI() instanceof SipURI uri)) return false;
        String local = platform.getLocalClientId();
        if (local == null || local.isBlank()) return false;
        var body = CascadePtzControlObserver.elements(request.getRawContent(), "Query");
        boolean control = body.isEmpty() && Request.MESSAGE.equals(request.getMethod());
        if (control) body = CascadePtzControlObserver.elements(request.getRawContent(), "Control");
        String target = body.get("DeviceID");
        if (target == null || target.isBlank() || !body.containsKey("CmdType")) return false;
        // To / Request-URI 可指向本机或同一个共享通道，不能借一个通道访问另一个。
        if ((!local.equals(to) && !target.equals(to)) || (!local.equals(uri.getUser()) && !target.equals(uri.getUser()))) return false;
        if (local.equals(target)) return !control;
        if (Request.SUBSCRIBE.equals(request.getMethod())) return false;
        return enabledBinding(upper, target) != null;
    }

    public boolean matchesDialogPeer(SIPRequest request) {
        String upper = SipUtils.getUserIdFromFromHeader(request);
        var platform = platforms.getByPlatformId(upper);
        return platform != null && matchesEndpoint(request, upper, platform, false);
    }

    boolean verifiedUpper(SIPRequest request) {
        String upper = SipUtils.getUserIdFromFromHeader(request);
        return matchesPeer(request, upper, platforms.getByPlatformId(upper), true);
    }

    public CascadeChannelDTO allowedChannel(SIPRequest request) {
        return allowedChannel(request, SipUtils.getUserIdFromToHeader(request));
    }

    CascadeChannelDTO allowedChannel(SIPRequest request, String target) {
        return allowedChannel(request, target, true);
    }

    // Only used after requiring the actual confirmed inbound dialog, exact tags and recorded peer identity.
    // Some peers use a different registered local SIP provider for in-dialog INFO.
    CascadeChannelDTO allowedDialogChannel(SIPRequest request) {
        return allowedChannel(request, SipUtils.getUserIdFromToHeader(request), false);
    }

    private CascadeChannelDTO allowedChannel(SIPRequest request, String target, boolean requirePeerPort) {
        String upper = SipUtils.getUserIdFromFromHeader(request);
        var p = platforms.getByPlatformId(upper);
        if (!matchesPeer(request, upper, p, requirePeerPort)) return null;
        return enabledBinding(upper, target);
    }

    private CascadeChannelDTO enabledBinding(String upper, String target) {
        var binding = channels.getByPlatformAndCascadeChannelId(upper, target);
        return binding != null && Integer.valueOf(1).equals(binding.getEnabled()) ? binding : null;
    }

    private boolean matchesPeer(SIPRequest request, String upper, CascadePlatformDTO platform, boolean requirePeerPort) {
        return upper != null && activeUpper(platform) && matchesEndpoint(request, upper, platform, requirePeerPort);
    }

    private boolean matchesEndpoint(SIPRequest request, String upper, CascadePlatformDTO platform, boolean requirePeerPort) {
        String registeredIp = platform.getPlatformIp();
        String transport = platform.getTransport() == null ? "UDP" : platform.getTransport();
        if (request.getMessageChannel() instanceof MessageChannel channel && !transport.equalsIgnoreCase(channel.getTransport())) return false;
        if (request.getHeader(ViaHeader.NAME) instanceof ViaHeader via && !transport.equalsIgnoreCase(via.getTransport())) return false;
        if ("TCP".equalsIgnoreCase(transport)) {
            return hasAddress(request.getRemoteAddress(), registeredIp);
        }

        if (!"UDP".equalsIgnoreCase(transport)) return false;
        var actualPeer = request.getPeerPacketSourceAddress();
        int actualPort = request.getPeerPacketSourcePort();
        var endpoint = udpInboundEndpoints.get(upper);
        if (endpoint != null) {
            String inboundIp = endpoint.ip() == null ? registeredIp : endpoint.ip();
            Integer inboundPort = endpoint.port();
            return inboundPort != null && inboundPort > 0 && inboundPort <= 65535 && hasAddress(actualPeer, inboundIp)
                && (!requirePeerPort || actualPort == inboundPort);
        }

        if (!requirePeerPort) return hasAddress(request.getRemoteAddress(), registeredIp);
        if (!hasAddress(actualPeer, registeredIp) || actualPort < 1 || actualPort > 65535) return false;
        Integer registeredPort = platform.getPlatformPort();
        // Older peers can preserve their registered SIP port in Via when NAT translates the packet source port.
        return registeredPort != null && (actualPort == registeredPort
            || hasAddress(request.getRemoteAddress(), registeredIp) && request.getRemotePort() == registeredPort);
    }

    private static boolean hasAddress(InetAddress actual, String configured) {
        return actual != null && actual.getHostAddress().equals(configured);
    }
}
