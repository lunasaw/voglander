package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.RegisterStatus.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.service.impl.CascadePlatformServiceImpl;
import io.github.lunasaw.voglander.repository.config.MybatisPlusConfig;
import io.github.lunasaw.voglander.repository.mapper.CascadePlatformMapper;
import io.github.lunasaw.voglander.web.api.cascade.CascadePlatformController;

/** BE-SIX-04. Exercise real SQLite records and run captured timers, including cancelled ones, on demand. */
class CascadeScheduleLifecycleTest {
    private record Timer(Runnable action, ScheduledFuture<?> future, long initialDelay, long period) {}

    private final SingleConnectionDataSource db = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final CascadePlatformManager platforms = spy(new CascadePlatformManager());
    private final CascadePlatformController controller = new CascadePlatformController();
    private final CascadeDeviceSupplier devices = spy(new CascadeDeviceSupplier());
    private final CascadeKeepaliveSender keepalive = mock(CascadeKeepaliveSender.class);
    private final CascadeClientScheduler scheduler = new CascadeClientScheduler(platforms, devices, keepalive);
    private final List<Timer> registrations = new ArrayList<>();
    private final List<Timer> beats = new ArrayList<>();
    private final List<Runnable> timeouts = new ArrayList<>();
    private final List<Long> targets = new ArrayList<>();
    private MockedStatic<ClientCommandSender> sender;
    private SqlSession session;

    @BeforeEach
    void setUp() {
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(db);
        var config = new MybatisConfiguration(new Environment("cascade", new JdbcTransactionFactory(), db));
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        var plugins = new MybatisPlusConfig();
        setField(plugins, "dataSource", db);
        config.addInterceptor(plugins.mybatisPlusInterceptor());
        config.addMapper(CascadePlatformMapper.class);
        session = new MybatisSqlSessionFactoryBuilder().build(config).openSession(true);
        var service = new CascadePlatformServiceImpl();
        setField(service, "baseMapper", session.getMapper(CascadePlatformMapper.class));
        setField(platforms, "cascadePlatformService", service);
        setField(controller, "cascadePlatformManager", platforms);
        setField(controller, "cascadeClientScheduler", scheduler);
        setField(controller, "sipClientProperties",
            new io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties());

        var clock = mock(ScheduledExecutorService.class);
        doAnswer(call -> {
            var timer = new Timer(call.getArgument(0), mock(ScheduledFuture.class), call.getArgument(1), call.getArgument(2));
            (timer.initialDelay() == 0 ? registrations : beats).add(timer);
            return timer.future();
        }).when(clock).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.SECONDS));
        doAnswer(call -> {
            timeouts.add(call.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(clock).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.SECONDS));
        setField(scheduler, "executor", clock);
        doAnswer(call -> {
            targets.add(call.<CascadePlatformDTO>getArgument(0).getId());
            return call.callRealMethod();
        }).when(devices).buildToDevice(any());
        when(keepalive.send(any(), any())).thenReturn(CompletableFuture.completedFuture(true));
        sender = mockStatic(ClientCommandSender.class);
        sender.when(() -> ClientCommandSender.sendRegisterCommand(any(), any(), anyInt())).thenReturn("test-registration");
    }

    @AfterEach
    void tearDown() {
        scheduler.destroy();
        if (sender != null) sender.close();
        if (session != null) session.close();
        db.destroy();
    }

    private Long addPlatform() {
        var row = new CascadePlatformDTO();
        row.setPlatformId("34020000002000000001");
        row.setLocalClientId("34020000001320000001");
        row.setPlatformDomain("3402000000");
        row.setPlatformIp("127.0.0.1");
        row.setPlatformPort(19991);
        row.setLocalIp("127.0.0.1");
        return platforms.add(row);
    }

    private void assertReplaced() {
        assertEquals(2, registrations.size());
        assertEquals(2, beats.size());
        for (var timers : List.of(registrations, beats)) {
            verify(timers.get(0).future()).cancel(false);
            verify(timers.get(1).future(), never()).cancel(anyBoolean());
        }
    }

    private void editAndRefresh(Long id, int expires, int interval) {
        var edit = new CascadePlatformDTO();
        edit.setId(id);
        edit.setRegisterExpires(expires);
        edit.setKeepaliveInterval(interval);
        assertTrue(platforms.update(edit));
        assertEquals(0, controller.refresh().get("code"));
        assertEquals(0, controller.refresh().get("code"));
        var detail = controller.getById(id).getData();
        assertEquals(expires, detail.getRegisterExpires());
        assertEquals(interval, detail.getKeepaliveInterval());
    }

    @Test
    void refreshAdoptsShorterThenLongerPeriodsAndIgnoresRetiredTasks() {
        Long id = addPlatform();
        scheduler.onApplicationReady();
        assertEquals(2400, registrations.get(0).period());
        assertEquals(60, beats.get(0).period());
        registrations.get(0).action().run();
        sender.verify(() -> ClientCommandSender.sendRegisterCommand(any(), any(), eq(3600)));
        assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
        assertTrue(platforms.updateRegisterStatus(id, ONLINE));

        // 改回初始周期时，第一代任务也必须失效。
        for (int index = 1; index <= 2; index++) {
            int expires = index == 1 ? 180 : 3600;
            int interval = index == 1 ? 10 : 60;
            sender.clearInvocations();
            clearInvocations(keepalive);
            editAndRefresh(id, expires, interval);
            assertEquals(index + 1, registrations.size());
            assertEquals(index + 1, beats.size());
            assertEquals(index == 1 ? 120 : 2400, registrations.get(index).period());
            assertEquals(interval, beats.get(index).initialDelay());
            assertEquals(interval, beats.get(index).period());
            for (var timers : List.of(registrations, beats)) {
                verify(timers.get(index - 1).future()).cancel(false);
                verify(timers.get(index).future(), never()).cancel(anyBoolean());
                timers.subList(0, index).forEach(timer -> timer.action().run());
            }
            sender.verifyNoInteractions();
            verifyNoInteractions(keepalive);
            assertEquals(ONLINE, platforms.getById(id).getRegisterStatus());
            registrations.get(index).action().run();
            sender.verify(() -> ClientCommandSender.sendRegisterCommand(any(), any(), eq(expires)));
            timeouts.get(index - 1).run();
            assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
            assertTrue(platforms.updateRegisterStatus(id, ONLINE));
            beats.get(index).action().run();
            verify(keepalive).send(any(), any());
            assertEquals(ONLINE, platforms.getById(id).getRegisterStatus());
        }
        verify(platforms, never()).updateRegisterStatus(id, OFFLINE);
    }

    @Test
    void refreshReplacesOnlyChangedTimerAndKeepsEffectivePeriods() {
        Long id = addPlatform();
        scheduler.onApplicationReady();
        assertTrue(platforms.updateRegisterStatus(id, ONLINE));
        editAndRefresh(id, 3600, 10);
        assertEquals(1, registrations.size());
        verify(registrations.get(0).future(), never()).cancel(anyBoolean());
        assertEquals(2, beats.size());
        verify(beats.get(0).future()).cancel(false);
        assertEquals(10, beats.get(1).period());
        beats.get(0).action().run();
        verifyNoInteractions(keepalive);
        sender.verifyNoInteractions();

        editAndRefresh(id, 90, 10);
        editAndRefresh(id, 89, 10); // 仍为最短 60 秒，发送时才读取最新有效期。
        assertReplaced();
        assertEquals(60, registrations.get(1).period());
        registrations.get(0).action().run();
        sender.verifyNoInteractions();
        assertEquals(ONLINE, platforms.getById(id).getRegisterStatus());
        beats.get(1).action().run();
        verify(keepalive).send(any(), any());
        registrations.get(1).action().run();
        sender.verify(() -> ClientCommandSender.sendRegisterCommand(any(), any(), eq(89)));
        assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
    }

    @Test
    void refreshPreservesInFlightRegistrationAndTimeout() {
        Long id = addPlatform();
        scheduler.onApplicationReady();
        registrations.get(0).action().run();
        assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
        sender.clearInvocations();
        editAndRefresh(id, 180, 10);
        assertReplaced();
        registrations.get(1).action().run();
        beats.get(1).action().run();
        sender.verifyNoInteractions();
        verifyNoInteractions(keepalive);
        assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
        timeouts.get(0).run();
        assertEquals(FAILED, platforms.getById(id).getRegisterStatus());
        beats.get(1).action().run();
        sender.verify(() -> ClientCommandSender.sendRegisterCommand(any(), any(), eq(180)));
        assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
    }

    @Test
    void refreshReplacesBothTimersForRecreatedPlatform() {
        Long oldId = addPlatform();
        scheduler.onApplicationReady();
        registrations.get(0).action().run();
        assertEquals(REGISTERING, platforms.getById(oldId).getRegisterStatus());
        assertTrue(platforms.updateRegisterStatus(oldId, ONLINE));
        var old = platforms.getById(oldId);
        assertTrue(controller.delete(oldId).getData());
        assertNull(platforms.getById(oldId));
        Long newId = addPlatform();
        assertNotEquals(oldId, newId);
        assertEquals(1, platforms.getById(newId).getEnabled());

        controller.refresh();
        controller.refresh();
        assertReplaced();
        registrations.get(1).action().run();
        scheduler.stopPlatform(oldId);
        scheduler.startPlatform(old);
        timeouts.get(0).run();
        assertEquals(REGISTERING, platforms.getById(newId).getRegisterStatus());
        assertTrue(platforms.updateRegisterStatus(newId, ONLINE));
        registrations.get(0).action().run();
        beats.get(0).action().run();
        beats.get(1).action().run();
        sender.verify(() -> ClientCommandSender.sendRegisterCommand(any(), any(), anyInt()), times(2));
        assertEquals(List.of(oldId, newId, newId), targets);
        verify(keepalive).send(any(), any());
        assertEquals(ONLINE, platforms.getById(newId).getRegisterStatus());
        assertReplaced();
    }

    @Test
    void reenableIgnoresOldTimersAndOnlyCurrentTimeoutCanFailRegistration() {
        Long id = addPlatform();
        scheduler.refreshRegistrations();
        registrations.get(0).action().run();
        assertTrue(controller.disable(id).getData());
        assertEquals(OFFLINE, platforms.getById(id).getRegisterStatus());
        assertEquals(0, platforms.getById(id).getEnabled());
        assertTrue(controller.enable(id).getData());
        assertEquals(1, platforms.getById(id).getEnabled());
        assertReplaced();
        registrations.get(0).action().run();
        beats.get(0).action().run();
        assertEquals(OFFLINE, platforms.getById(id).getRegisterStatus());
        registrations.get(1).action().run();
        timeouts.get(0).run();
        assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
        timeouts.get(1).run();
        assertEquals(FAILED, platforms.getById(id).getRegisterStatus());
        assertEquals(List.of(id, id), targets);
    }

    @Test
    void refreshRetiresDeletedRowEvenWithoutReplacement() {
        Long id = addPlatform();
        scheduler.refreshRegistrations();
        assertTrue(platforms.delete(id));
        scheduler.refreshRegistrations();
        verify(registrations.get(0).future()).cancel(false);
        verify(beats.get(0).future()).cancel(false);
        assertNull(platforms.getById(id));
    }

    @Test
    void stopAfterDeletionUsesStoredPrimaryKey() {
        Long id = addPlatform();
        scheduler.refreshRegistrations();
        assertTrue(platforms.delete(id));
        scheduler.stopPlatform(id);
        verify(registrations.get(0).future()).cancel(false);
        verify(beats.get(0).future()).cancel(false);
    }

    @Test
    void refreshRetiresDisabledRowAndMarksItOffline() {
        Long id = addPlatform();
        scheduler.refreshRegistrations();
        assertTrue(platforms.updateRegisterStatus(id, ONLINE));
        assertTrue(platforms.disablePlatform(id));
        scheduler.refreshRegistrations();
        verify(registrations.get(0).future()).cancel(false);
        verify(beats.get(0).future()).cancel(false);
        assertEquals(OFFLINE, platforms.getById(id).getRegisterStatus());
        registrations.get(0).action().run();
        beats.get(0).action().run();
        assertTrue(targets.isEmpty());
    }

    @Test
    void failedOrIncompleteReadKeepsExistingEnabledTasks() {
        Long id = addPlatform();
        scheduler.refreshRegistrations();
        doThrow(new IllegalStateException("read failed")).doReturn(new Page<CascadePlatformDTO>(1, 200))
            .when(platforms).getPage(any(), anyInt(), anyInt());
        scheduler.refreshRegistrations();
        doThrow(new IllegalStateException("verification failed")).doCallRealMethod().when(platforms).getById(id);
        scheduler.refreshRegistrations();
        scheduler.refreshRegistrations();
        assertEquals(1, registrations.size());
        assertEquals(1, beats.size());
        verify(registrations.get(0).future(), never()).cancel(anyBoolean());
        verify(beats.get(0).future(), never()).cancel(anyBoolean());
        registrations.get(0).action().run();
        assertEquals(REGISTERING, platforms.getById(id).getRegisterStatus());
        assertEquals(List.of(id), targets);
    }

    @Test
    void refreshCannotRestartBetweenStopAndDisableWrite() throws Exception {
        Long id = addPlatform();
        scheduler.refreshRegistrations();
        var beforeWrite = new CountDownLatch(1);
        var allowWrite = new CountDownLatch(1);
        doAnswer(call -> {
            beforeWrite.countDown();
            assertTrue(allowWrite.await(10, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(platforms).disablePlatform(id);
        var disable = new FutureTask<>(() -> controller.disable(id).getData());
        var refresh = new FutureTask<Void>(scheduler::refreshRegistrations, null);
        var worker = new Thread(refresh);
        new Thread(disable).start();
        try {
            assertTrue(beforeWrite.await(5, TimeUnit.SECONDS));
            worker.start();
            await().atMost(5, TimeUnit.SECONDS).until(() -> refresh.isDone() || worker.getState() == Thread.State.BLOCKED);
        } finally {
            allowWrite.countDown();
        }
        assertTrue(disable.get(5, TimeUnit.SECONDS));
        refresh.get(5, TimeUnit.SECONDS);
        assertEquals(0, platforms.getById(id).getEnabled());
        assertEquals(1, registrations.size());
        assertEquals(1, beats.size());
        verify(registrations.get(0).future()).cancel(false);
        verify(beats.get(0).future()).cancel(false);
    }
}
