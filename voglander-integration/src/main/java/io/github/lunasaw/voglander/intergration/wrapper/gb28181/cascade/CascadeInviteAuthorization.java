package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** SIP identity, verified transport peer and enabled mapping decide access, never the SDP origin/name. */
@Component
@RequiredArgsConstructor
public class CascadeInviteAuthorization {
    private final CascadePlatformManager platforms;
    private final CascadeChannelManager channels;

    public boolean knownUpper(SIPRequest request) {
        return platforms.getByPlatformId(SipUtils.getUserIdFromFromHeader(request)) != null;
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

    private CascadeChannelDTO allowedChannel(SIPRequest request, String target, boolean requireRegistrationPort) {
        String upper = SipUtils.getUserIdFromFromHeader(request);
        var p = platforms.getByPlatformId(upper);
        if (p == null || !Integer.valueOf(1).equals(p.getEnabled())
            || !Integer.valueOf(1).equals(p.getRegisterStatus()) || request.getRemoteAddress() == null
            || !request.getRemoteAddress().getHostAddress().equals(p.getPlatformIp())) return null;
        if (requireRegistrationPort && "UDP".equalsIgnoreCase(p.getTransport()) && p.getPlatformPort() != null
            && request.getRemotePort() != p.getPlatformPort()) return null;
        var binding = channels.getByPlatformAndCascadeChannelId(upper, target);
        return binding != null && Integer.valueOf(1).equals(binding.getEnabled()) ? binding : null;
    }
}
