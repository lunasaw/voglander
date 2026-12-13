package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.RegisterStatus;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;

@ExtendWith(MockitoExtension.class)
class CascadeClientCurrentTargetTest {
    @Mock private CascadePlatformManager manager;
    @Mock private CascadeKeepaliveSender keepalive;
    @Mock private ScheduledExecutorService timer;
    @Mock private MockedStatic<ClientCommandSender> commands;

    private CascadePlatformDTO current;
    private Runnable registerTask;
    private Runnable heartbeatTask;

    @BeforeEach
    void registerThenEditAndRefresh() {
        current = platform(5061, 19991, 3600);
        when(manager.getById(1L)).thenAnswer(invocation -> current);
        when(manager.getPage(any(), anyInt(), anyInt())).thenAnswer(invocation -> {
            var page = new Page<CascadePlatformDTO>(1, 200, 1);
            page.setRecords(List.of(current));
            return page;
        });

        // 在静态发送替身所在的线程手动执行真实任务，避免依赖定时器和网络。
        when(timer.scheduleWithFixedDelay(any(), anyLong(), anyLong(), eq(TimeUnit.SECONDS))).thenAnswer(invocation -> {
            if (invocation.<Long>getArgument(1) == 0) {
                registerTask = invocation.getArgument(0);
            } else {
                heartbeatTask = invocation.getArgument(0);
            }
            return mock(ScheduledFuture.class);
        });
        var scheduler = new CascadeClientScheduler(manager, new CascadeDeviceSupplier(), keepalive);
        ReflectionTestUtils.setField(scheduler, "executor", timer);
        scheduler.onApplicationReady();
        registerTask.run();
        verifyRegistration(5061, 19991, 3600);
        commands.clearInvocations();

        current = platform(5062, 19993, 1800);
        current.setRegisterStatus(RegisterStatus.ONLINE);
        scheduler.refreshRegistrations();
        scheduler.refreshRegistrations();
        // 有效期改变只替换续期，保活沿用原任务；再次刷新不重复排程。
        verify(timer).scheduleWithFixedDelay(any(), eq(0L), eq(2400L), eq(TimeUnit.SECONDS));
        verify(timer).scheduleWithFixedDelay(any(), eq(0L), eq(1200L), eq(TimeUnit.SECONDS));
        verify(timer).scheduleWithFixedDelay(any(), eq(60L), eq(60L), eq(TimeUnit.SECONDS));
        verify(timer, times(3)).scheduleWithFixedDelay(any(), anyLong(), anyLong(), eq(TimeUnit.SECONDS));
    }

    @Test
    void renewalUsesEditedDevicesAndExpiryAfterRefresh() {
        registerTask.run();
        verifyRegistration(5062, 19993, 1800);
    }

    @Test
    void onlineHeartbeatUsesEditedDevices() {
        heartbeatTask.run();
        var from = ArgumentCaptor.forClass(FromDevice.class);
        var to = ArgumentCaptor.forClass(ToDevice.class);
        verify(keepalive).send(from.capture(), to.capture());
        assertEquals(19993, to.getValue().getPort());
        assertEquals(5062, from.getValue().getPort());
        commands.verifyNoInteractions();
    }

    @Test
    void offlineHeartbeatRegistersAtEditedTarget() {
        current.setRegisterStatus(RegisterStatus.OFFLINE);
        heartbeatTask.run();
        verifyRegistration(5062, 19993, 1800);
        verifyNoInteractions(keepalive);
    }

    @Test
    void missedHeartbeatsRegisterAtEditedTarget() {
        when(keepalive.send(any(), any())).thenReturn(CompletableFuture.completedFuture(false));
        for (int i = 0; i < 3; i++) {
            heartbeatTask.run();
        }
        commands.verifyNoInteractions();
        heartbeatTask.run();
        verify(keepalive, times(3)).send(any(), any());
        verifyRegistration(5062, 19993, 1800);
    }

    @Test
    void disabledOrRegisteringPlatformDoesNotSend() {
        clearInvocations(manager);
        current.setEnabled(0);
        registerTask.run();
        heartbeatTask.run();
        current.setEnabled(1);
        current.setRegisterStatus(RegisterStatus.REGISTERING);
        registerTask.run();
        heartbeatTask.run();
        commands.verifyNoInteractions();
        verifyNoInteractions(keepalive);
        verify(manager, never()).updateRegisterStatus(any(), anyInt());
    }

    private void verifyRegistration(int localPort, int remotePort, int expires) {
        var from = ArgumentCaptor.forClass(FromDevice.class);
        var to = ArgumentCaptor.forClass(ToDevice.class);
        var expiry = ArgumentCaptor.forClass(Integer.class);
        commands.verify(() -> ClientCommandSender.sendRegisterCommand(from.capture(), to.capture(), expiry.capture()));
        assertEquals(remotePort, to.getValue().getPort());
        assertEquals(localPort, from.getValue().getPort());
        assertEquals(expires, expiry.getValue());
    }

    private static CascadePlatformDTO platform(int localPort, int remotePort, int expires) {
        var platform = new CascadePlatformDTO();
        platform.setId(1L);
        platform.setPlatformId("upstream");
        platform.setPlatformIp("127.0.0.1");
        platform.setPlatformPort(remotePort);
        platform.setLocalClientId("local");
        platform.setLocalIp("127.0.0.1");
        platform.setLocalPort(localPort);
        platform.setRegisterExpires(expires);
        platform.setEnabled(1);
        return platform;
    }
}
