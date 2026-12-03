package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import java.util.Objects;

import javax.sip.DialogState;
import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import javax.sip.address.SipURI;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.EventHeader;
import javax.sip.header.ExpiresHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import gov.nist.javax.sip.stack.SIPDialog;
import io.github.lunasaw.sip.common.transmit.ResponseCmd;
import io.github.lunasaw.sip.common.transmit.event.request.SipRequestProcessorAbstract;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Extra processor for the Lab fixture only. Normal SUBSCRIBE and non-Lab traffic belong to Sip-Proxy. */
@Component
@Slf4j
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"voglander.protocol-lab.enabled", "sip.client.enabled"}, havingValue = "true")
class LabBodylessSubscribeProcessor extends SipRequestProcessorAbstract {

    private final VoglanderSipClientProperties client;
    private final VoglanderSipServerProperties server;
    private final LabSessionHolder target;
    private final LabSubscriptionDialogs dialogs;
    private final LabSubscribeListener listener;

    // Sip-Proxy 1.8.7 discovers the method through this field on each bean.
    private static final String method = Request.SUBSCRIBE;

    @Override
    public void process(RequestEvent event) {
        process(event, event.getServerTransaction());
    }

    @Override
    public synchronized void process(RequestEvent event, ServerTransaction supplied) {
        Request request = event.getRequest();
        ServerTransaction transaction = supplied != null ? supplied : event.getServerTransaction();
        if (transaction == null || !method.equals(request.getMethod())) return;
        var wireEvent = (EventHeader) request.getHeader(EventHeader.NAME);
        var from = (FromHeader) request.getHeader(FromHeader.NAME);
        var to = (ToHeader) request.getHeader(ToHeader.NAME);
        var cseq = (CSeqHeader) request.getHeader(CSeqHeader.NAME);
        var expiry = (ExpiresHeader) request.getHeader(ExpiresHeader.NAME);
        var callId = (CallIdHeader) request.getHeader(CallIdHeader.NAME);
        if (wireEvent == null || from == null || to == null || expiry == null || cseq == null || callId == null
            || !method.equals(cseq.getMethod()) || expiry.getExpires() < 0 || from.getTag() == null) return;

        var session = target.current();
        String clientId = session != null && session.getClientId() != null ? session.getClientId() : client.getClientId();
        String platformId = session != null && session.getServerId() != null ? session.getServerId() : server.getServerId();
        if (clientId == null || platformId == null || !clientId.equals(user(to.getAddress().getURI()))
            || !clientId.equals(user(request.getRequestURI())) || !platformId.equals(user(from.getAddress().getURI()))) return;
        var key = new LabSubscriptionDialogs.Key(callId.getCallId(), from.getTag(), platformId);
        byte[] content = request.getRawContent();
        if (content != null && content.length > 0) {
            // Observe only: the SDK still validates and answers the XML initial request.
            // The lease cannot be updated unless its validated callback also recorded this CSeq.
            if (expiry.getExpires() > 0) {
                dialogs.observePackage(key, cseq.getSeqNumber(), wireEvent.getEventType(), wireEvent.getEventId());
            }
            return;
        }
        if (!(event.getDialog() instanceof SIPDialog dialog) || !dialog.isServer()
            || dialog.getState() != DialogState.CONFIRMED || dialog.getCallId() == null
            || !Objects.equals(dialog.getCallId().getCallId(), callId.getCallId())
            || !Objects.equals(from.getTag(), dialog.getRemoteTag())
            || to.getTag() == null || !Objects.equals(to.getTag(), dialog.getLocalTag())) return;

        var update = dialogs.accept(key, cseq.getSeqNumber(), expiry.getExpires(),
            wireEvent.getEventType(), wireEvent.getEventId());
        if (update == null) return;
        if (!update.replay()) listener.applyDialog(update);
        try {
            Response response = ResponseCmd.response(Response.OK).requestEvent(event).serverTransaction(transaction)
                .header(SipRequestUtils.createExpiresHeader(update.expires())).buildResponse();
            transaction.sendResponse(response);
            log.info("Lab 已应答同对话订阅, callId={}, cseq={}, expires={}", callId.getCallId(), cseq.getSeqNumber(), update.expires());
        } catch (Exception e) {
            log.warn("Lab 同对话订阅应答发送失败, callId={}, cseq={}", callId.getCallId(), cseq.getSeqNumber(), e);
        }
    }

    private static String user(javax.sip.address.URI uri) {
        return uri instanceof SipURI sip ? sip.getUser() : null;
    }
}
