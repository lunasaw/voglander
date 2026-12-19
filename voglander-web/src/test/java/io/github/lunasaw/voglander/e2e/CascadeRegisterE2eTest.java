package io.github.lunasaw.voglander.e2e;

import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.RegisterStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.getField;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.sip.ResponseEvent;
import javax.sip.message.Request;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.annotation.Transactional;

import gov.nist.javax.sip.address.AddressFactoryImpl;
import gov.nist.javax.sip.header.HeaderFactoryImpl;
import gov.nist.javax.sip.message.SIPResponse;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientRegisterFailureEvent;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientRegisterSuccessEvent;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.gbproxy.client.transmit.response.register.ClientRegisterResponseProcessor;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeClientRegisterListener;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeClientScheduler;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.repository.mapper.CascadePlatformMapper;
import io.github.lunasaw.voglander.web.api.cascade.CascadePlatformController;

/**
 * TC-CAS-REG-02/03 + #358。定时器和模拟 REGISTER 应答在测试线程执行，SQLite 写入随用例回滚。
 * 即使禁用 SIP 监听，另建 Spring 上下文仍会覆盖 SDK 的全局 MESSAGE 处理器，
 * 使后续真实 PTZ 和告警消息离开原有的模拟设备和分片分发器。与其他 SIP 用例共用上下文。
 */
@RecordApplicationEvents
@Transactional
class CascadeRegisterE2eTest extends BaseE2eTest {

    private static final String PLATFORM_ID = "34020000002000000099";
    private static final String LOCAL_ID = "34020000001320000099";

    @Autowired private ApplicationEventPublisher publisher;
    @Autowired private ApplicationEvents events;
    @Autowired private CascadePlatformManager platforms;
    @Autowired private CascadePlatformMapper mapper;
    @Autowired private CascadePlatformController controller;
    @Autowired private CascadeClientScheduler scheduler;

    private final List<Runnable> timeouts = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();
    private MockedStatic<ClientCommandSender> sender;
    private ScheduledExecutorService original;
    private Runnable register;
    private Long originalId;
    private Long id;

    @BeforeEach
    void startRegistration() {
        original = (ScheduledExecutorService) getField(scheduler, "executor");
        var clock = mock(ScheduledExecutorService.class);
        doAnswer(inv -> {
            if (inv.<Long>getArgument(1) == 0) register = inv.getArgument(0);
            return mock(ScheduledFuture.class);
        }).when(clock).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.SECONDS));
        doAnswer(inv -> {
            timeouts.add(inv.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(clock).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.SECONDS));
        setField(scheduler, "executor", clock);
        sender = mockStatic(ClientCommandSender.class);
        sender.when(() -> ClientCommandSender.sendRegisterCommand(any(), any(), anyInt())).thenAnswer(inv -> {
            String callId = "registration-" + sent.size();
            sent.add(callId);
            return callId;
        });
        id = addPlatform();
        originalId = id;
        controller.refresh();
        register.run();
        assertEquals(1, sent.size());
        assertState(1, REGISTERING);
    }

    @AfterEach
    void cleanup() {
        try {
            // Deletion without refresh leaves the original task alive until explicitly retired.
            scheduler.stopPlatform(originalId);
            if (!java.util.Objects.equals(id, originalId)) scheduler.stopPlatform(id);
        } finally {
            setField(scheduler, "executor", original);
            if (sender != null) sender.close();
        }
    }

    private Long addPlatform() {
        var dto = new CascadePlatformDTO();
        dto.setPlatformId(PLATFORM_ID);
        dto.setLocalClientId(LOCAL_ID);
        dto.setLocalIp("127.0.0.1");
        dto.setPlatformIp("127.0.0.1");
        dto.setPlatformPort(19991);
        dto.setPlatformDomain("3402000000");
        return platforms.add(dto);
    }

    private void replacePlatform() {
        Long old = id;
        assertTrue(controller.delete(old).getData());
        assertNull(mapper.selectById(old));
        id = addPlatform();
        assertNotEquals(old, id);
        assertState(1, OFFLINE);
    }

    private void respond(int attempt, int code, String userId) throws Exception {
        var headers = new HeaderFactoryImpl();
        var response = new SIPResponse();
        response.setStatusCode(code);
        response.setHeader(headers.createCallIdHeader(sent.get(attempt)));
        response.setHeader(headers.createCSeqHeader(1L, Request.REGISTER));
        response.setHeader(headers.createToHeader(new AddressFactoryImpl().createAddress("sip:" + userId + "@127.0.0.1"), "test"));
        var event = new ResponseEvent(this, null, null, response);
        // Capture the REGISTER before the SDK drops the Call-ID. Also deliver its uncorrelated
        // Spring event, which must never reapply a terminal result or target a new row.
        new CascadeClientRegisterListener(scheduler, publisher, Runnable::run).onResponse(event);
        var sdk = new ClientRegisterResponseProcessor();
        sdk.setPublisher(publisher);
        Class<?> eventType = code == 200 ? ClientRegisterSuccessEvent.class : ClientRegisterFailureEvent.class;
        long before = events.stream(eventType).count();
        sdk.process(event);
        assertEquals(before + 1, events.stream(eventType).count());
    }

    private void assertState(int enabled, int status, Integer... expectedEvents) {
        var row = mapper.selectById(id);
        var detail = controller.getById(id).getData();
        var statuses = events.stream(SseRelayEvent.class)
            .filter(e -> "cascade.register".equals(e.getTopic()))
            .map(e -> {
                assertEquals(PLATFORM_ID, e.getData().get("platformId"));
                return e.getData().get("registerStatus");
            }).toList();
        assertAll(() -> assertEquals(enabled, row.getEnabled()),
            () -> assertEquals(status, row.getRegisterStatus()),
            () -> assertEquals(id, detail.getId()),
            () -> assertEquals(enabled, detail.getEnabled()),
            () -> assertEquals(status, detail.getRegisterStatus()),
            () -> assertEquals(List.of(expectedEvents), statuses));
    }

    @Test
    void registerSuccess_setsOnlineStatus() throws Exception {
        respond(0, 200, PLATFORM_ID);
        assertState(1, ONLINE, ONLINE);
        respond(0, 200, PLATFORM_ID);
        respond(0, 403, LOCAL_ID);
        assertState(1, ONLINE, ONLINE);
    }

    @Test
    void registerFailure_setsFailedStatus() throws Exception {
        respond(0, 403, LOCAL_ID);
        assertState(1, FAILED, FAILED);
        respond(0, 403, PLATFORM_ID);
        respond(0, 200, LOCAL_ID);
        assertState(1, FAILED, FAILED);
    }

    @Test
    void disabledPlatformRejectsBothLateResults() throws Exception {
        assertTrue(controller.disable(id).getData());
        controller.refresh();
        assertState(0, OFFLINE);
        respond(0, 200, PLATFORM_ID);
        assertState(0, OFFLINE);
        respond(0, 403, LOCAL_ID);
        assertState(0, OFFLINE);
        assertTrue(controller.enable(id).getData());
        register.run();
        respond(0, 200, PLATFORM_ID);
        respond(0, 403, LOCAL_ID);
        assertState(1, REGISTERING);
        respond(1, 403, LOCAL_ID);
        assertState(1, FAILED, FAILED);
    }

    @Test
    void replacementRejectsResultsBeforeFirstSend() throws Exception {
        replacePlatform();
        respond(0, 200, PLATFORM_ID);
        assertState(1, OFFLINE);
        respond(0, 403, LOCAL_ID);
        assertEquals(1, sent.size());
        assertState(1, OFFLINE);
    }

    @Test
    void replacementAcceptsOnlyItsOwnResponse() throws Exception {
        replacePlatform();
        controller.refresh();
        register.run();
        assertEquals(2, sent.size());
        assertState(1, REGISTERING);
        respond(0, 200, PLATFORM_ID);
        assertState(1, REGISTERING);
        respond(0, 403, LOCAL_ID);
        assertState(1, REGISTERING);
        respond(1, 200, LOCAL_ID);
        assertState(1, ONLINE, ONLINE);
    }

    @Test
    void retryRejectsOldAttemptAndTimeout() throws Exception {
        timeouts.get(0).run();
        assertState(1, FAILED);
        register.run();
        assertEquals(2, sent.size());
        timeouts.get(0).run();
        respond(0, 403, PLATFORM_ID);
        respond(0, 200, LOCAL_ID);
        assertState(1, REGISTERING);
        respond(1, 403, PLATFORM_ID);
        assertState(1, FAILED, FAILED);
    }

    @Test
    void conditionalWriteRejectsInactiveRows() throws Exception {
        assertTrue(platforms.disablePlatform(id));
        respond(0, 200, PLATFORM_ID);
        assertState(0, REGISTERING);
        assertTrue(platforms.enablePlatform(id));
        assertTrue(platforms.updateRegisterStatus(id, OFFLINE));
        register.run();
        assertState(1, REGISTERING);
        assertTrue(platforms.updateRegisterStatus(id, OFFLINE));
        respond(1, 403, LOCAL_ID);
        assertState(1, OFFLINE);
    }
}
