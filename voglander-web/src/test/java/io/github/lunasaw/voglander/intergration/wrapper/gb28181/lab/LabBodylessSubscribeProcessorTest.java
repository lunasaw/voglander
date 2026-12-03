package io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

import javax.sip.DialogState;
import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import javax.sip.SipFactory;
import javax.sip.header.CallIdHeader;

import org.junit.jupiter.api.Test;

import gov.nist.javax.sip.stack.SIPDialog;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;

class LabBodylessSubscribeProcessorTest {
    private static final String DEVICE = "34020000001320000011";
    private static final String PLATFORM = "34020000002000000001";
    private final LabSubscriptionDialogs dialogs = new LabSubscriptionDialogs();
    private final LabSubscribeListener listener = mock(LabSubscribeListener.class);
    private final ServerTransaction transaction = mock(ServerTransaction.class);
    private final SIPDialog serverDialog = mock(SIPDialog.class);
    private final LabBodylessSubscribeProcessor processor = newProcessor();

    private LabBodylessSubscribeProcessor newProcessor() {
        VoglanderSipClientProperties client = new VoglanderSipClientProperties();
        client.setClientId(DEVICE);
        VoglanderSipServerProperties server = new VoglanderSipServerProperties();
        server.setServerId(PLATFORM);
        return new LabBodylessSubscribeProcessor(client, server, new LabSessionHolder(), dialogs, listener);
    }

    @Test
    void refreshAndUnsubscribeUseSameOriginalDialogWithIdempotentReplay() throws Exception {
        fixture();
        processor.process(event(2, 120, "presence.mobile", "local", DEVICE));
        processor.process(event(2, 120, "presence.mobile", "local", DEVICE));
        processor.process(event(3, 0, "presence.mobile", "local", DEVICE));
        processor.process(event(3, 0, "presence.mobile", "local", DEVICE));
        processor.process(event(4, 120, "presence.mobile", "local", DEVICE));

        verify(listener).applyDialog(new LabSubscriptionDialogs.Update(
            LabSubscriptionDialogs.Kind.MOBILE_POSITION, PLATFORM, 120, 7, false));
        verify(listener).applyDialog(new LabSubscriptionDialogs.Update(
            LabSubscriptionDialogs.Kind.MOBILE_POSITION, PLATFORM, 0, 7, false));
        verifyNoMoreInteractions(listener);
        verify(transaction, times(4)).sendResponse(argThat(response -> response.getStatusCode() == 200));
    }

    @Test
    void ignoresMismatchedTargetEventTagAndOldCseq() throws Exception {
        fixture();
        processor.process(event(2, 120, "presence.alarm", "local", DEVICE));
        processor.process(event(2, 120, "presence.mobile", "fake", DEVICE));
        processor.process(event(2, 120, "presence.mobile", "local", "34020000001320000012"));
        processor.process(event(0, 120, "presence.mobile", "local", DEVICE));
        when(serverDialog.getState()).thenReturn(DialogState.EARLY);
        processor.process(event(2, 120, "presence.mobile", "local", DEVICE));
        verifyNoInteractions(listener, transaction);
    }

    private void fixture() throws Exception {
        var initial = request(1, 60, "presence.mobile", "local", DEVICE);
        when(serverDialog.isServer()).thenReturn(true);
        when(serverDialog.getState()).thenReturn(DialogState.CONFIRMED);
        when(serverDialog.getLocalTag()).thenReturn("local");
        when(serverDialog.getRemoteTag()).thenReturn("remote");
        when(serverDialog.getCallId()).thenReturn((CallIdHeader) initial.getHeader(CallIdHeader.NAME));
        dialogs.observePackage(new LabSubscriptionDialogs.Key("test-id@localhost", "remote", PLATFORM),
            1, "presence.mobile", null);
        dialogs.initial(LabSubscriptionDialogs.Kind.MOBILE_POSITION,
            new LabSubscriptionDialogs.Key("test-id@localhost", "remote", PLATFORM), 1, 60, 7);
    }

    private RequestEvent event(int seq, int expires, String kind, String tag, String recipient) throws Exception {
        return new RequestEvent(this, transaction, serverDialog, request(seq, expires, kind, tag, recipient));
    }

    private javax.sip.message.Request request(int seq, int expires, String kind, String tag, String recipient) throws Exception {
        return SipFactory.getInstance().createMessageFactory().createRequest(
            "SUBSCRIBE sip:" + recipient + "@127.0.0.1:15071 SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP 127.0.0.1:15060;branch=z9hG4bKfixture\r\n"
            + "From: <sip:" + PLATFORM + "@127.0.0.1:15060>;tag=remote\r\n"
            + "To: <sip:" + recipient + "@127.0.0.1:15071>;tag=" + tag + "\r\n"
            + "Call-ID: test-id@localhost\r\nCSeq: " + seq + " SUBSCRIBE\r\n"
            + "Event: " + kind + "\r\nExpires: " + expires + "\r\nMax-Forwards: 70\r\nContent-Length: 0\r\n\r\n");
    }
}
