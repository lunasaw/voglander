package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.RegisterStatus;
import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;
import io.github.lunasaw.voglander.web.api.cascade.CascadePlatformController;

/** 同步执行捕获的周期任务，让分页、状态回写和回读共用测试事务。 */
class CascadeClientPaginationTest extends BaseTest {
    @Autowired
    private CascadePlatformManager manager;

    private final List<Runnable> registrations = new ArrayList<>();
    private final List<Runnable> keepalives = new ArrayList<>();
    private final CascadeKeepaliveSender keepaliveSender = mock(CascadeKeepaliveSender.class);
    private final CascadePlatformController controller = new CascadePlatformController();
    private final CascadePlatformDTO enabled = new CascadePlatformDTO();
    private CascadePlatformManager reader;
    private CascadeClientScheduler scheduler;

    @BeforeEach
    void setUpScheduler() {
        enabled.setEnabled(1);
        reader = spy(manager);
        scheduler = new CascadeClientScheduler(reader, new CascadeDeviceSupplier(), keepaliveSender);
        var timer = mock(ScheduledExecutorService.class);
        doAnswer(call -> {
            var tasks = call.<Long>getArgument(1) == 0 ? registrations : keepalives;
            tasks.add(call.getArgument(0));
            var future = mock(ScheduledFuture.class);
            when(future.cancel(false)).thenThrow(new AssertionError("刷新不应取消已有任务"));
            return future;
        }).when(timer).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
        ReflectionTestUtils.setField(scheduler, "executor", timer);
        ReflectionTestUtils.setField(controller, "cascadeClientScheduler", scheduler);
    }

    @AfterEach
    void tearDownScheduler() {
        scheduler.destroy();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 201})
    void startupAndRepeatedRefreshScheduleAllEnabledPlatforms(int count) {
        var expected = addEnabled(count);
        var second = manager.getPage(enabled, 2, 200);
        assertThat(second.getTotal()).isEqualTo(count);
        assertThat(second.getRecords()).hasSize(count - 200);

        scheduler.onApplicationReady();
        assertThat(registrations).hasSize(count);
        assertThat(keepalives).hasSize(count);
        assertThat(controller.refresh().get("code")).isEqualTo(0);
        assertThat(controller.refresh().get("code")).isEqualTo(0);
        assertTaskTargets(expected);
    }

    @Test
    void manualRefreshSkipsDisabledAndReservedPlatforms() {
        scheduler.onApplicationReady();
        assertThat(registrations).isEmpty();
        assertThat(keepalives).isEmpty();

        var expected = addEnabled(401);
        addPlatform(UniqueKeyFactory.deviceId(), 0);
        addPlatform(StartupExampleIdentity.UPSTREAM_PLATFORM_ID, 1);
        assertThat(controller.refresh().get("code")).isEqualTo(0);
        assertTaskTargets(expected);
    }

    @Test
    void sameSecondPagesUseIdAsTieBreaker() {
        var ids = addEnabled(201);
        var first = manager.getPage(enabled, 1, 200).getRecords();
        var second = manager.getPage(enabled, 2, 200).getRecords();
        assertThat(first.get(0).getPlatformId()).isEqualTo(ids.get(200));
        assertThat(first.get(199).getPlatformId()).isEqualTo(ids.get(1));
        assertThat(second).extracting(CascadePlatformDTO::getPlatformId).containsExactly(ids.get(0));
    }

    enum BadPage { FAILURE, EMPTY, DUPLICATE }

    @ParameterizedTest
    @EnumSource(BadPage.class)
    void invalidSecondPageLeavesExistingTasksIntact(BadPage fault) {
        var existing = addEnabled(1);
        scheduler.onApplicationReady();
        var added = addEnabled(200);
        if (fault == BadPage.FAILURE) {
            doThrow(new IllegalStateException("second page unavailable")).when(reader).getPage(any(), eq(2), eq(200));
        } else {
            var second = manager.getPage(enabled, 2, 200);
            second.setRecords(fault == BadPage.EMPTY ? List.of() : List.of(manager.getByPlatformId(added.get(0))));
            doReturn(second).when(reader).getPage(any(), eq(2), eq(200));
        }

        controller.refresh();
        verify(reader).getPage(any(), eq(2), eq(200));
        assertTaskTargets(existing);
    }

    private List<String> addEnabled(int count) {
        var ids = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            String id = UniqueKeyFactory.deviceId();
            addPlatform(id, 1);
            ids.add(id);
        }
        return ids;
    }

    private void addPlatform(String id, int status) {
        var platform = new CascadePlatformDTO();
        platform.setPlatformId(id);
        platform.setLocalClientId(UniqueKeyFactory.deviceId());
        platform.setPlatformIp("127.0.0.1");
        platform.setPlatformPort(5060);
        platform.setPlatformDomain("3402000000");
        platform.setLocalIp("127.0.0.1");
        platform.setEnabled(status);
        platform.setCreateTime(LocalDateTime.of(2026, 1, 1, 0, 0));
        manager.add(platform);
    }

    private void assertTaskTargets(List<String> expected) {
        assertThat(registrations).hasSize(expected.size());
        assertThat(keepalives).hasSize(expected.size());
        var registered = new ArrayList<String>();
        var keptAlive = new ArrayList<String>();
        try (var sender = mockStatic(ClientCommandSender.class)) {
            sender.when(() -> ClientCommandSender.sendRegisterCommand(any(), any(), eq(3600))).thenAnswer(call -> {
                registered.add(call.<ToDevice>getArgument(1).getUserId());
                return "synthetic-call-" + registered.size();
            });
            registrations.forEach(Runnable::run);
            assertThat(registered).containsExactlyInAnyOrderElementsOf(expected);
            for (String id : expected) {
                var platform = manager.getByPlatformId(id);
                assertThat(platform.getRegisterStatus()).isEqualTo(RegisterStatus.REGISTERING);
                manager.updateRegisterStatus(platform.getId(), RegisterStatus.ONLINE);
            }
            when(keepaliveSender.send(any(), any())).thenAnswer(call -> {
                keptAlive.add(call.<ToDevice>getArgument(1).getUserId());
                return CompletableFuture.completedFuture(true);
            });
            keepalives.forEach(Runnable::run);
            assertThat(keptAlive).containsExactlyInAnyOrderElementsOf(expected);
        }
    }
}
