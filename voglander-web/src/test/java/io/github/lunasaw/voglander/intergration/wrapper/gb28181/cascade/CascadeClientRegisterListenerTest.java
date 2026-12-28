package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.RegisterStatus.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sip.ClientTransaction;
import javax.sip.ResponseEvent;
import javax.sip.header.AuthorizationHeader;
import javax.sip.SipListener;
import javax.sip.header.CSeqHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import gov.nist.javax.sip.address.AddressFactoryImpl;
import gov.nist.javax.sip.header.HeaderFactoryImpl;
import gov.nist.javax.sip.message.SIPResponse;
import io.github.lunasaw.gbproxy.client.config.SipClientProperties;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.layer.SipLayer;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ArchiveInfoTransport;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.start.ServerStart;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.start.SipServerConfig;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;

class CascadeClientRegisterListenerTest {

    private static final String PLATFORM_ID = "44010000002000000001";
    private static final String LOCAL_ID = "34020000001320000001";
    private static final String CALL_ID = "active-register";

    private final CascadePlatformManager platforms = mock(CascadePlatformManager.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    private final CascadeClientScheduler scheduler = new CascadeClientScheduler(platforms, new CascadeDeviceSupplier(), null);
    private final SipListener sdk = mock(SipListener.class);
    private SipListener listener;
    private Runnable renew;
    private Runnable keepalive;
    private CascadePlatformDTO platform;

    @BeforeEach
    void start() {
        platform = new CascadePlatformDTO();
        platform.setId(7L);
        platform.setEnabled(1);
        platform.setPlatformId(PLATFORM_ID);
        platform.setPlatformIp("127.0.0.1");
        platform.setLocalClientId(LOCAL_ID);
        platform.setRegisterExpires(3600);
        when(platforms.getById(7L)).thenReturn(platform);
        var timer = mock(ScheduledExecutorService.class);
        setField(scheduler, "executor", timer);
        scheduler.startPlatform(platform);
        var task = ArgumentCaptor.forClass(Runnable.class);
        verify(timer).scheduleWithFixedDelay(task.capture(), eq(0L), anyLong(), eq(TimeUnit.SECONDS));
        renew = task.getValue();
        verify(timer).scheduleWithFixedDelay(task.capture(), longThat(delay -> delay > 0), anyLong(), eq(TimeUnit.SECONDS));
        keepalive = task.getValue();
        try (var sender = mockStatic(ClientCommandSender.class)) {
            sender.when(() -> ClientCommandSender.sendRegisterCommand(any(), any(), anyInt())).thenReturn(CALL_ID);
            renew.run();
        }
        clearInvocations(platforms);

        // Capture the actual listener installed on both listening points without binding sockets.
        var layer = mock(SipLayer.class);
        var server = new ServerStart();
        var client = new SipClientProperties();
        client.setDomain("127.0.0.1");
        setField(server, "voglanderClientProperties", new VoglanderSipClientProperties());
        setField(server, "voglanderServerProperties", new VoglanderSipServerProperties());
        setField(server, "sipClientProperties", client);
        setField(server, "sipServerConfig", new SipServerConfig());
        setField(server, "sipLayer", layer);
        setField(server, "sipListener", sdk);
        setField(server, "archiveInfo", new ArchiveInfoTransport());
        setField(server, "registerListener", new CascadeClientRegisterListener(scheduler, publisher, Runnable::run));
        server.run();
        var bound = ArgumentCaptor.forClass(SipListener.class);
        verify(layer, times(2)).addListeningPoint(anyString(), anyInt(), bound.capture(), anyBoolean());
        listener = bound.getValue();
    }

    @AfterEach
    void cleanup() {
        scheduler.destroy();
    }

    private void receive(String method, int status, String callId, String userId) throws Exception {
        var headers = new HeaderFactoryImpl();
        var response = new SIPResponse();
        response.setStatusCode(status);
        response.setHeader(headers.createCSeqHeader(1L, method));
        if (callId != null) response.setHeader(headers.createCallIdHeader(callId));
        response.setHeader(headers.createToHeader(new AddressFactoryImpl().createAddress("sip:" + userId + "@127.0.0.1"), "test"));
        var event = new ResponseEvent(this, null, null, response);
        listener.processResponse(event);
        verify(sdk).processResponse(event);
    }

    private void assertAccepted(int status, String userId, int code) throws Exception {
        when(platforms.completeRegistration(7L, PLATFORM_ID, LOCAL_ID, status)).thenReturn(true);
        receive(Request.REGISTER, code, CALL_ID, userId);
        verify(platforms).completeRegistration(7L, PLATFORM_ID, LOCAL_ID, status);
        var event = ArgumentCaptor.forClass(SseRelayEvent.class);
        verify(publisher).publishEvent(event.capture());
        assertEquals("cascade.register", event.getValue().getTopic());
        assertEquals(PLATFORM_ID, event.getValue().getData().get("platformId"));
        assertEquals(status, event.getValue().getData().get("registerStatus"));
    }

    @Test
    void authenticatedRejectionFailsOnlyTheMatchingAttempt() throws Exception {
        receive(Request.REGISTER, 401, CALL_ID, PLATFORM_ID);
        verifyNoInteractions(platforms, publisher);
        var headers = new HeaderFactoryImpl();
        var response = new SIPResponse();
        response.setStatusCode(401);
        response.setHeader(headers.createCSeqHeader(2L, Request.REGISTER));
        response.setHeader(headers.createCallIdHeader(CALL_ID));
        response.setHeader(headers.createToHeader(new AddressFactoryImpl().createAddress("sip:" + PLATFORM_ID + "@127.0.0.1"), "test"));
        var tx = mock(ClientTransaction.class);
        var request = mock(Request.class);
        when(tx.getRequest()).thenReturn(request);
        when(request.getHeader(AuthorizationHeader.NAME)).thenReturn(headers.createAuthorizationHeader("Digest"));
        when(platforms.completeRegistration(7L, PLATFORM_ID, LOCAL_ID, FAILED)).thenReturn(true);
        var event = new ResponseEvent(this, tx, null, response);
        listener.processResponse(event);
        listener.processResponse(event);
        verify(platforms).completeRegistration(7L, PLATFORM_ID, LOCAL_ID, FAILED);
        verify(sdk, times(2)).processResponse(event);
        platform.setRegisterStatus(FAILED);
        try (var sender = mockStatic(ClientCommandSender.class)) {
            renew.run();
            keepalive.run();
            sender.verifyNoInteractions();
            platform.setUpdateTime(java.time.LocalDateTime.of(2026, 1, 1, 1, 0));
            keepalive.run();
            sender.verify(() -> ClientCommandSender.sendRegisterCommand(any(), any(), eq(3600)));
        }
    }

    @Test
    void successEvent_shouldResolveByPlatformId() throws Exception {
        assertAccepted(ONLINE, PLATFORM_ID, 200);
    }

    @Test
    void waitForInitialQueryIsReleasedByTheMatchingCallOnly() throws Exception {
        when(platforms.completeRegistration(7L, PLATFORM_ID, LOCAL_ID, ONLINE)).thenReturn(true);
        var result = java.util.concurrent.CompletableFuture.supplyAsync(() -> scheduler.awaitRegistration(platform));
        receive(Request.REGISTER, 200, "stale", PLATFORM_ID);
        receive(Request.REGISTER, 200, CALL_ID, PLATFORM_ID);
        assertEquals(true, result.get(1, TimeUnit.SECONDS));
        scheduler.stopPlatform(7L);
        assertEquals(false, scheduler.awaitRegistration(platform));
    }

    @Test
    void failureEvent_shouldFallbackToLocalClientId() throws Exception {
        assertAccepted(FAILED, LOCAL_ID, 403);
    }

    @Test
    void ignoresUnrelatedAndIntermediateResponses() throws Exception {
        receive(Request.MESSAGE, 200, CALL_ID, PLATFORM_ID);
        receive(Request.REGISTER, 200, null, PLATFORM_ID);
        receive(Request.REGISTER, 200, CALL_ID, "another");
        receive(Request.REGISTER, 403, "other-call", LOCAL_ID);
        receive(Request.REGISTER, 100, CALL_ID, PLATFORM_ID);
        receive(Request.REGISTER, 401, CALL_ID, PLATFORM_ID);
        receive(Request.REGISTER, 302, CALL_ID, PLATFORM_ID);
        var malformed = mock(Response.class);
        when(malformed.getHeader(CSeqHeader.NAME)).thenThrow(new IllegalArgumentException());
        var event = new ResponseEvent(this, null, null, malformed);
        listener.processResponse(event);
        verify(sdk).processResponse(event);
        verifyNoInteractions(platforms, publisher);
        assertAccepted(ONLINE, PLATFORM_ID, 200);
    }
}
