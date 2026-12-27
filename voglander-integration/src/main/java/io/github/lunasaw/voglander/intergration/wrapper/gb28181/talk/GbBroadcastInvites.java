package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.sip.common.enums.ContentTypeEnum;
import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import io.github.lunasaw.sip.common.transmit.ResponseCmd;
import io.github.lunasaw.sip.common.transmit.SipTransactionRegistry;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sip.ServerTransaction;
import javax.sip.address.SipURI;
import javax.sip.header.SubjectHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Response;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** Answer only the reverse leg of an operator-initiated, single-channel broadcast on this node. */
@Slf4j
@Component
@RequiredArgsConstructor
public class GbBroadcastInvites {
    private static final Pattern SSRC = Pattern.compile("(?m)^y=([0-9]{1,10})\\r?$");
    private final GbTalkService talk;
    private final DeviceManager devices;

    public boolean answer(String call, String contextKey) {
        var ctx = SipTransactionRegistry.getContext(contextKey);
        if (ctx == null || !(ctx.getOriginalRequest() instanceof SIPRequest req)
            || call == null || !call.equals(SipUtils.getCallId(req)) || req.getRawContent() == null) return false;
        String offer = new String(req.getRawContent(), StandardCharsets.US_ASCII);
        if (offer.lines().noneMatch("s=Broadcast"::equals)) return false;
        String device = SipUtils.getUserIdFromFromHeader(req);
        String channel = talk.broadcastChannel(device);
        if (channel == null) return false;
        ServerTransaction tx = ctx.getServerTransaction();
        if (tx == null && req.getTransaction() instanceof ServerTransaction original) tx = original;
        try {
            var row = devices.getDtoByDeviceId(device);
            String server = SipUtils.getUserIdFromToHeader(req);
            var subject = (SubjectHeader) req.getHeader(SubjectHeader.NAME);
            var match = SSRC.matcher(offer);
            if (row == null || req.getRemoteAddress() == null || !req.getRemoteAddress().getHostAddress().equals(row.getIp())
                || !Objects.equals(row.getPort(), req.getRemotePort()) || req.getTo().getTag() != null
                || subject == null || !match.find() || !subject.getSubject().equals(server + ":" + match.group(1) + "," + channel + ":0")
                || DialogRegistry.get(call) != null) {
                ResponseCmd.sendResponse(Response.FORBIDDEN, ctx.getOriginalEvent(), tx);
                return true;
            }
            int ssrc = Integer.parseUnsignedInt(match.group(1));
            ServerTransaction bound = tx;
            if (bound == null || !talk.acceptBroadcast(device, channel, call, offer, ssrc,
                (ip, port) -> sendOk(req, bound, call, server, ip, port, ssrc))) {
                ResponseCmd.sendResponse(Response.TEMPORARILY_UNAVAILABLE, ctx.getOriginalEvent(), tx);
            }
        } catch (IllegalArgumentException badMedia) {
            ResponseCmd.sendResponse(Response.NOT_ACCEPTABLE_HERE, ctx.getOriginalEvent(), tx);
        } catch (Exception failed) {
            log.warn("Broadcast reply failed for device {}, {}", device, failed.getClass().getSimpleName());
            ResponseCmd.sendResponse(Response.SERVER_INTERNAL_ERROR, ctx.getOriginalEvent(), tx);
        }
        return true;
    }

    private static void sendOk(SIPRequest req, ServerTransaction tx, String call, String server,
                               String ip, int port, int ssrc) throws Exception {
        String sdp = "v=0\r\no=" + server + " 0 0 IN IP4 " + ip + "\r\ns=Broadcast\r\nc=IN IP4 " + ip
            + "\r\nt=0 0\r\nm=audio " + port + " RTP/AVP 8\r\na=sendonly\r\na=rtpmap:8 PCMA/8000\r\ny="
            + String.format("%010d", Integer.toUnsignedLong(ssrc)) + "\r\n";
        var ok = SipRequestUtils.createResponse(Response.OK, req);
        ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(UUID.randomUUID().toString().replace("-", ""));
        var contact = SipRequestUtils.createContactHeader(server, ip + ":" + req.getLocalPort());
        ((SipURI) contact.getAddress().getURI()).setTransportParam(req.getTopmostVia().getTransport());
        ok.setHeader(contact);
        ok.setContent(sdp, ContentTypeEnum.APPLICATION_SDP.getContentTypeHeader());
        tx.sendResponse(ok);
        if (tx.getDialog() != null) DialogRegistry.register(call, tx.getDialog());
    }
}
