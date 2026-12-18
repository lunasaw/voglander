package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import javax.sip.address.SipURI;
import javax.sip.header.SubjectHeader;
import javax.sip.message.Request;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gbproxy.server.entity.InviteRequest;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sip.common.transmit.SipSender;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Invite;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** GB28181 initial dialog. Pre-authorize exactly the bytes and identifiers sent by the stateful SIP SDK. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = ManagedProtocol.ENABLED, havingValue = "true")
public final class ManagedSignaling {
    private final ServerDeviceSupplier supplier;
    private final DeviceSessionCache sessions;
    private final ManagedSettings settings;

    public record Offer(Invite invite, Runnable send) {}

    public Offer prepare(String channel, String address, int port, String start, String end) {
        var source = supplier.getServerFromDevice();
        var to = sessions.getToDevice(settings.device);
        if (to == null || !settings.platform.equals(source.getUserId()) || !settings.sends(settings.device, channel)) {
            throw new IllegalStateException("Unregistered managed cascade peer");
        }
        var from = FromDevice.getInstance(source.getUserId(), source.getIp(), source.getPort(), source.getTransport());
        to.setUserId(channel);
        to.setToTag(null);
        to.setStreamMode(StreamModeEnum.UDP.name());
        var body = start == null ? new InviteRequest(channel, StreamModeEnum.UDP, address, port)
            : new InviteRequest(channel, StreamModeEnum.UDP, address, port, start, end);
        // GB/T 28181 uses a ten-digit y= field. SDK generates the nine-digit suffix.
        body.setSsrc((start == null ? "0" : "1") + body.getSsrc());
        String sdp = start == null ? body.getContent() : body.getBackContent();
        String call = UUID.randomUUID() + "@" + from.getIp();
        var invite = new Invite(call, from.getFromTag(), settings.platform, channel, address, port, body.getSsrc(),
            sha(sdp.getBytes(StandardCharsets.UTF_8)));
        return new Offer(invite, () -> {
            String actual = SipSender.request(from, to, Request.INVITE).content(sdp)
                .subject(body.getSubject(settings.platform)).callId(call).send();
            if (!call.equals(actual)) throw new IllegalStateException("Managed dialogue was not dispatched");
        });
    }

    public static Invite received(SIPRequest request, String callId, String platform, String channel,
                                  String address, int port, String ssrc) {
        if (!(request.getRequestURI() instanceof SipURI destination) || !channel.equals(destination.getUser())
            || !callId.equals(request.getCallId().getCallId()) || request.getRawContent() == null
            || !(request.getHeader(SubjectHeader.NAME) instanceof SubjectHeader subject)
            || !(channel + ":" + ssrc + "," + platform + ":0").equals(subject.getSubject())) {
            throw new IllegalArgumentException("Unexpected managed INVITE");
        }
        return new Invite(callId, request.getFrom().getTag(), platform, channel, address, port, ssrc,
            sha(request.getRawContent()));
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
