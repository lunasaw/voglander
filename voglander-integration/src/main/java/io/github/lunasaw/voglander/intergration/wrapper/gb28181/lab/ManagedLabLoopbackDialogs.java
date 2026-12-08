package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import gov.nist.javax.sip.stack.SIPDialog;
import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import javax.sip.DialogState;
import javax.sip.ResponseEvent;
import javax.sip.address.SipURI;
import javax.sip.header.CallIdHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;

/** Refreshes only an already-owned managed loopback UAC dialog from the SIP stack's confirmed final response. */
public final class ManagedLabLoopbackDialogs {
    private ManagedLabLoopbackDialogs() {}

    public static void refresh(ResponseEvent event,String device) {
        if(device==null||!device.matches("[0-9]{20}")||event.getResponse()==null
            ||!(event.getDialog() instanceof SIPDialog dialog)||dialog.isServer()
            ||dialog.getState()!=DialogState.CONFIRMED||event.getResponse().getStatusCode()!=Response.OK
            ||!(event.getResponse().getHeader(CallIdHeader.NAME) instanceof CallIdHeader responseId)
            ||!(event.getResponse().getHeader(CSeqHeader.NAME) instanceof CSeqHeader cseq)
            ||!Request.INVITE.equals(cseq.getMethod())) return;
        if(dialog.getRemoteParty()==null||dialog.getRemoteTarget()==null
            ||!(dialog.getRemoteParty().getURI() instanceof SipURI peer)
            ||!(dialog.getRemoteTarget().getURI() instanceof SipURI contact)
            ||!"127.0.0.1".equals(contact.getHost())
            ||!fixtureUser(device,peer.getUser())||!fixtureUser(device,contact.getUser())) return;
        String id=responseId.getCallId();
        if(id==null||dialog.getCallId()==null||!id.equals(dialog.getCallId().getCallId())
            ||DialogRegistry.get(id)==null) return;
        DialogRegistry.register(id,dialog);
    }

    private static boolean fixtureUser(String device,String user) {
        return device.equals(user)||(device.substring(0,18)+"01").equals(user);
    }
}
