package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.MessageFactoryImpl;
import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gbproxy.client.transmit.request.info.InfoRequestProcessor;
import io.github.lunasaw.gbproxy.server.enums.PlayActionEnums;
import io.github.lunasaw.gbproxy.server.transmit.request.info.ServerInfoRequestProcessor;
import io.github.lunasaw.sip.common.transmit.ResponseCmd;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ArchiveInfoTransport;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import javax.sip.Dialog;
import javax.sip.DialogState;
import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import static io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.ArchiveControl.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CascadeArchiveInfoProcessorTest {
    private static final String UPPER = "34020000002000000001";
    private static final String CALL = "cascade-recording";
    private final ServerTransaction transaction = mock(ServerTransaction.class);
    private final Dialog dialog = mock(Dialog.class);
    private final CascadeInviteAuthorization acl = mock(CascadeInviteAuthorization.class);
    private final CascadeMediaInviteListener sessions = mock(CascadeMediaInviteListener.class);
    private final CascadeChannelDTO binding = new CascadeChannelDTO();
    private final ArchiveInfoTransport nativeTransport = mock(ArchiveInfoTransport.class);
    private final ArchiveControl handle = mock(ArchiveControl.class);
    private final InfoRequestProcessor client = mock(InfoRequestProcessor.class);
    private final ServerInfoRequestProcessor server = mock(ServerInfoRequestProcessor.class);
    private final CascadeLiveSource.Stream stream = stream(handle, null);
    private CascadeArchiveInfoProcessor.Overlay processor;
    private CascadeArchiveInfoProcessor.ServerOverlay other;

    @BeforeEach
    void setUp() {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("sessions", sessions);
        beans.registerSingleton("acl", acl);
        beans.registerSingleton("transport", nativeTransport);
        var authorization = beans.getBeanProvider(CascadeInviteAuthorization.class);
        processor = new CascadeArchiveInfoProcessor.Overlay(client, beans.getBeanProvider(CascadeMediaInviteListener.class),
            authorization, beans.getBeanProvider(ArchiveInfoTransport.class));
        other = new CascadeArchiveInfoProcessor.ServerOverlay(server, authorization);
        when(dialog.getState()).thenReturn(DialogState.CONFIRMED);
        when(dialog.getLocalTag()).thenReturn("local");
        when(dialog.getRemoteTag()).thenReturn("remote");
        when(acl.knownUpper(any())).thenReturn(true);
        when(acl.allowedDialogChannel(any())).thenReturn(binding);
        when(sessions.archiveForControl(CALL, UPPER, binding)).thenReturn(stream);
        when(handle.durationSeconds()).thenReturn(30L);
        when(handle.active()).thenReturn(true);
    }

    @Test
    void deviceReplyCompletesOnlyOriginalTransactionAndServerOverlayCannotPreAck() throws Exception {
        var pending = new CompletableFuture<Result>();
        when(handle.execute(12, new Pause())).thenReturn(pending);
        var event = event(PlayActionEnums.PLAY_RESUME.getControlBody());
        try (var replies = mockStatic(ResponseCmd.class)) {
            other.process(event);
            processor.process(event);
            verify(handle).execute(12, new Pause());
            verifyNoInteractions(client, server, nativeTransport);
            replies.verifyNoInteractions();
            assertTrue(pending.complete(Result.APPLIED));
            assertFalse(pending.complete(Result.REJECTED));
            replies.verify(() -> ResponseCmd.sendResponse(200, event, transaction));
            replies.verifyNoMoreInteractions();
        }
    }

    @Test
    void revokedMappingWhileAwaitingDeviceCannotProduceA200() throws Exception {
        when(acl.allowedDialogChannel(any())).thenReturn(binding).thenReturn(null);
        when(handle.execute(12, new Pause())).thenReturn(CompletableFuture.completedFuture(Result.APPLIED));
        expect(event(PlayActionEnums.PLAY_RESUME.getControlBody()), 403);
        verify(handle).execute(12, new Pause());
    }

    @Test
    void mapsConfirmedCommandsIncludingBoundedAbsoluteOffsets() throws Exception {
        when(handle.execute(12, new Resume())).thenReturn(CompletableFuture.completedFuture(Result.APPLIED));
        when(handle.execute(12, new Seek(7, 30))).thenReturn(CompletableFuture.completedFuture(Result.APPLIED));
        when(handle.execute(12, new Seek(8, 12))).thenReturn(CompletableFuture.completedFuture(Result.APPLIED));
        when(handle.execute(12, new Speed(2.0))).thenReturn(CompletableFuture.completedFuture(Result.APPLIED));
        expect(event(PlayActionEnums.PLAY_NOW.getControlBody()), 200);
        expect(event(PlayActionEnums.PLAY_RANGE.getControlBody(7L)), 200);
        expect(event("PLAY RTSP/1.0\r\nCSeq: 2\r\nRange: npt=8-12\r\n"), 200);
        expect(event(PlayActionEnums.PLAY_SPEED.getControlBody(2.0)), 200);
        verify(handle).execute(12, new Resume());
        verify(handle).execute(12, new Seek(7, 30));
        verify(handle).execute(12, new Seek(8, 12));
        verify(handle).execute(12, new Speed(2.0));
        verifyNoInteractions(nativeTransport);
    }

    @Test
    void lostSessionLateReplyUnsupportedRejectionAndFailureNeverReportSuccess() throws Exception {
        var event = event(PlayActionEnums.PLAY_NOW.getControlBody());
        var late = new CompletableFuture<Result>();
        when(handle.execute(12, new Resume())).thenReturn(CompletableFuture.completedFuture(Result.UNSUPPORTED))
            .thenReturn(CompletableFuture.completedFuture(Result.REJECTED))
            .thenReturn(CompletableFuture.failedFuture(new IllegalStateException()))
            .thenReturn(CompletableFuture.completedFuture(Result.EXPIRED))
            .thenReturn(CompletableFuture.completedFuture(Result.BUSY))
            .thenReturn(late);
        expect(event, 501);
        expect(event, 502);
        expect(event, 502);
        expect(event, 481);
        expect(event, 503);
        try (var replies = mockStatic(ResponseCmd.class)) {
            processor.process(event);
            when(sessions.archiveForControl(CALL, UPPER, binding)).thenReturn(stream(handle, null));
            late.complete(Result.APPLIED);
            replies.verify(() -> ResponseCmd.sendResponse(481, event, transaction));
            replies.verifyNoMoreInteractions();
        }
    }

    @Test
    void rejectsWrongTypeMalformedAndConflictingCommandsBeforeExecution() throws Exception {
        expect(event("PLAY RTSP/1.0", "text/plain"), 415);
        for (var body : new String[]{"x".repeat(2049), "OTHER RTSP/1.0", "PLAY RTSP/1.0\r\nScale: NaN",
            "PLAY RTSP/1.0\r\nScale: bad", "PLAY RTSP/1.0\r\nScale: 8.1", "PLAY RTSP/1.0\r\nScale: 0.1",
            "PLAY RTSP/1.0\r\nScale: 1\r\nScale: 2", "PLAY RTSP/1.0\r\nScale: 1\r\nRange: npt=1-",
            "PLAY RTSP/1.0\r\nRange: npt=1-31", "PLAY RTSP/1.0\r\nRange: npt=30-",
            "PLAY RTSP/1.0\r\nRange: npt=5-3", "PLAY RTSP/1.0\r\nRange: npt=0-0",
            "PAUSE RTSP/1.0\r\nPauseTime: 7", "PAUSE RTSP/1.0\r\nRange: npt=1-"}) {
            expect(event(body), 400);
        }
        verify(handle, never()).execute(anyLong(), any());
    }

    @Test
    void ordinaryArchivesReturn501BeforeParsingWhileNativeGbStatusIsPassedThrough() throws Exception {
        when(sessions.archiveForControl(CALL, UPPER, binding)).thenReturn(stream(() -> {}, null))
            .thenReturn(stream(() -> {}, "native-call"));
        expect(event("not a payload", "text/plain"), 501);
        var pause = event(PlayActionEnums.PLAY_RESUME.getControlBody());
        when(nativeTransport.send(eq("native-call"), startsWith("PAUSE RTSP/1.0"), eq(3)))
            .thenReturn(CompletableFuture.completedFuture(488));
        expect(pause, 488);
        verify(nativeTransport).send(eq("native-call"), startsWith("PAUSE RTSP/1.0"), eq(3));
        verify(handle, never()).execute(anyLong(), any());
    }

    @Test
    void nativeTeardownWaitsForLowerReceiptAndFinishesOnlyThatArchive() throws Exception {
        var nativeStream = stream(() -> {}, "native-call");
        when(sessions.archiveForControl(CALL, UPPER, binding)).thenReturn(nativeStream);
        when(nativeTransport.send(eq("native-call"), startsWith("TEARDOWN RTSP/1.0"), eq(3)))
            .thenReturn(CompletableFuture.completedFuture(488))
            .thenReturn(CompletableFuture.completedFuture(200));
        String body = "TEARDOWN RTSP/1.0\r\nCSeq: 1098\r\n\r\n";
        expect(event(body + "Scale: 2.0"), 400);
        expect(event(body), 488);
        verify(sessions, never()).finishArchive(any(), any());
        expect(event(body), 200);
        verify(sessions).finishArchive(CALL, nativeStream);
    }

    @Test
    void preservesDialogAclAndUnknownPeerDelegation() throws Exception {
        var event = event(PlayActionEnums.PLAY_NOW.getControlBody());
        when(dialog.getState()).thenReturn(DialogState.EARLY).thenReturn(DialogState.CONFIRMED);
        expect(event, 481);
        when(dialog.getLocalTag()).thenReturn("other").thenReturn("local");
        expect(event, 481);
        when(dialog.getRemoteTag()).thenReturn("other").thenReturn("remote");
        expect(event, 481);
        when(acl.allowedDialogChannel(any())).thenReturn(null).thenReturn(binding);
        expect(event, 403);
        when(sessions.archiveForControl(CALL, UPPER, binding)).thenReturn(null);
        expect(event, 481);
        when(acl.knownUpper(any())).thenReturn(false);
        processor.process(event);
        other.process(event);
        verify(client).process(event, transaction);
        verify(server).process(event, transaction);
        verify(handle, never()).execute(anyLong(), any());
        verifyNoInteractions(nativeTransport);
    }

    private static CascadeLiveSource.Stream stream(Runnable release, String nativeCall) {
        return new CascadeLiveSource.Stream("127.0.0.1", "", "vhost", "archive", "one", release, nativeCall);
    }

    private void expect(RequestEvent event, int status) {
        try (var replies = mockStatic(ResponseCmd.class)) {
            processor.process(event);
            replies.verify(() -> ResponseCmd.sendResponse(status, event, transaction));
            replies.verifyNoMoreInteractions();
        }
    }

    private RequestEvent event(String body) throws Exception {
        return event(body, "Application/MANSRTSP");
    }

    private RequestEvent event(String body, String type) throws Exception {
        var wire = "INFO sip:34020000001310000001@127.0.0.1 SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-test\r\n"
            + "From: <sip:" + UPPER + "@127.0.0.1>;tag=remote\r\n"
            + "To: <sip:34020000001310000001@127.0.0.1>;tag=local\r\n"
            + "Call-ID: " + CALL + "\r\nCSeq: 12 INFO\r\nMax-Forwards: 70\r\n"
            + "Content-Type: " + type + "\r\nContent-Length: "
            + body.getBytes(StandardCharsets.US_ASCII).length + "\r\n\r\n" + body;
        var request = (SIPRequest) new MessageFactoryImpl().createRequest(wire);
        when(dialog.getCallId()).thenReturn(request.getCallId());
        return new RequestEvent(this, transaction, dialog, request);
    }
}
