package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import java.net.InetAddress;
import java.util.Map;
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

    @Getter
    @Setter
    private Map<String, UdpInboundEndpoint> udpInboundEndpoints = Map.of();

    public record UdpInboundEndpoint(String ip, Integer port) {}

    public boolean knownUpper(SIPRequest request) {
        return platforms.getByPlatformId(SipUtils.getUserIdFromFromHeader(request)) != null;
    }

    static boolean activeUpper(CascadePlatformDTO platform) {
        return CascadePlatformManager.isActiveUpper(platform);
    }

    DeviceAgreementEnum forwardingTarget(CascadeChannelDTO channel) {
        return channels.forwardingTarget(channel);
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
        var binding = channels.getByPlatformAndCascadeChannelId(upper, target);
        return binding != null && Integer.valueOf(1).equals(binding.getEnabled()) ? binding : null;
    }

    private boolean matchesPeer(SIPRequest request, String upper, CascadePlatformDTO platform, boolean requirePeerPort) {
        if (upper == null || !activeUpper(platform)) return false;
        String registeredIp = platform.getPlatformIp();
        if (!"UDP".equalsIgnoreCase(platform.getTransport())) {
            return hasAddress(request.getRemoteAddress(), registeredIp);
        }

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
