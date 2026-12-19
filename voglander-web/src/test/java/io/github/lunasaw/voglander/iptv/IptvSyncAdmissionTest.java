package io.github.lunasaw.voglander.iptv;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.common.constant.CacheConstants;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Trigger;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCreateResultDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.iptv.IptvSnapshotLoader;
import io.github.lunasaw.voglander.service.iptv.IptvSyncHandler;
import io.github.lunasaw.voglander.service.iptv.IptvSyncJob;
import io.github.lunasaw.voglander.service.iptv.IptvSyncService;
import io.github.lunasaw.voglander.service.iptv.IptvSyncService.Status;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.support.TransactionOperations;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IptvSyncAdmissionTest {
    private final LocalDateTime slot = LocalDateTime.of(2026, 1, 1, 2, 0);
    private final RedisLockUtil locks = mock(RedisLockUtil.class);
    private final BizTaskCreateService creator = mock(BizTaskCreateService.class);
    private final IptvSyncLogManager logs = mock(IptvSyncLogManager.class);
    private IptvSyncService service(boolean enabled) {
        var handlers = new LongTaskHandlerRegistry(enabled ? List.of(new IptvSyncHandler(null, null, logs)) : List.of());
        return new IptvSyncService(handlers, locks, creator, logs, TransactionOperations.withoutTransaction());
    }

    @Test
    void refusesDisabledExecutionWithoutAcceptingWork() {
        assertThat(service(false).manual(Mode.FULL).status()).isEqualTo(Status.DISABLED);
        assertThat(service(false).scheduled(Mode.FULL, slot).status()).isEqualTo(Status.DISABLED);
        verifyNoInteractions(locks, logs, creator);
    }

    @Test
    void disablesSubmissionWorkerAndRecoveryWhenEitherTaskSwitchIsOff() {
        var runner = new ApplicationContextRunner()
            .withUserConfiguration(IptvSyncService.class, IptvSyncJob.class, IptvSyncHandler.class, LongTaskHandlerRegistry.class)
            .withBean(IptvApiProperties.class, IptvApiProperties::new)
            .withBean(IptvSnapshotLoader.class, () -> mock(IptvSnapshotLoader.class))
            .withBean(IptvSyncManager.class, () -> mock(IptvSyncManager.class))
            .withBean(IptvSyncLogManager.class, () -> logs)
            .withInitializer(context -> context.getBeanFactory().registerSingleton("redisLockUtil", locks))
            .withBean(BizTaskCreateService.class, () -> creator)
            .withBean(TransactionOperations.class, TransactionOperations::withoutTransaction)
            .withPropertyValues("iptv.api.enable=true");
        for (String flags : new String[]{"", "voglander.task.runtime-enabled=false", "voglander.task.runtime-enabled=on",
            "voglander.task.runtime-enabled=true,voglander.task.enabled=false"}) {
            runner.withPropertyValues(flags.isEmpty() ? new String[0] : flags.split(",")).run(context -> {
                assertThat(context).hasNotFailed().doesNotHaveBean(IptvSyncJob.class).doesNotHaveBean(IptvSyncHandler.class);
                var sync = context.getBean(IptvSyncService.class);
                assertThat(sync.manual(Mode.FULL).status()).isEqualTo(Status.DISABLED);
                assertThat(sync.scheduled(Mode.INCREMENTAL, slot).status()).isEqualTo(Status.DISABLED);
            });
        }
        runner.withPropertyValues("voglander.task.runtime-enabled=true").run(context -> {
            assertThat(context).hasSingleBean(IptvSyncJob.class).hasSingleBean(IptvSyncHandler.class);
            assertThat(context.getBean(LongTaskHandlerRegistry.class).contains(TaskConstant.IPTV_SYNC)).isTrue();
        });
        verifyNoInteractions(locks, logs, creator);
    }

    @Test
    void scheduleAndRecoveryUseTheExistingBusinessEntryPoints() {
        var startup = new IptvApiProperties();
        startup.setEnable(true);
        startup.setSyncCron("* * * * * *");
        var service = mock(IptvSyncService.class);
        var job = new IptvSyncJob(startup, service, logs);
        when(service.scheduled(any(), any())).thenReturn(new IptvSyncService.Submission(Status.ACCEPTED, 1L));
        job.schedule();
        var dispatch = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(service).scheduled(eq(Mode.INCREMENTAL), dispatch.capture());
        assertThat(dispatch.getValue().getNano()).isZero();
        job.recover();
        verify(logs).recover();
    }

    @Test
    void lockTimeoutNeverUnlocksAnotherOwner() {
        when(locks.generateLockValue()).thenReturn("owner");
        assertThat(service(true).manual(Mode.FULL).status()).isEqualTo(Status.BUSY);
        verify(locks).tryLock(CacheConstants.IPTV_SYNC_LOCK, "owner", 10, 1);
        verify(locks, never()).unLock(any(), any());
        verifyNoInteractions(logs, creator);
    }

    @Test
    void rejectsActiveOrRepeatedScheduleEvenAfterRedisLeaseExpiry() {
        acquire();
        when(logs.hasActive()).thenReturn(true, false);
        when(logs.scheduled(slot)).thenReturn(true);
        assertThat(service(true).manual(Mode.FULL).status()).isEqualTo(Status.BUSY);
        assertThat(service(true).scheduled(Mode.FULL, slot).status()).isEqualTo(Status.BUSY);
        verifyNoInteractions(creator);
    }

    @Test
    void bindsOnlyTrustedTaskTypeOwnerAndPayloadWithSingleAttempt() {
        acquire();
        var task = new BizTaskDTO();
        task.setTaskId("task");
        var execution = new BizTaskExecutionDTO();
        execution.setExecutionId("exec");
        when(creator.createResult(any())).thenReturn(new BizTaskCreateResultDTO(true, task, execution));
        when(logs.reserve("task", "exec", Mode.FULL, Trigger.SCHEDULED, slot)).thenReturn(100L);
        var accepted = service(true).scheduled(Mode.FULL, slot);
        assertThat(accepted.status()).isEqualTo(Status.ACCEPTED);
        assertThat(accepted.logId()).isEqualTo(100L);
        verify(locks).unLock(CacheConstants.IPTV_SYNC_LOCK, "owner");
        var capture = ArgumentCaptor.forClass(TaskCreateCommand.class);
        verify(creator).createResult(capture.capture());
        var command = capture.getValue();
        assertThat(command.taskType()).isEqualTo(TaskConstant.IPTV_SYNC);
        assertThat(command.taskMode()).isEqualTo("ONCE");
        assertThat(command.maxAttempts()).isEqualTo(1);
        assertThat(command.payload().keySet()).containsExactly("mode");
        var handler = new IptvSyncHandler(null, null, logs);
        var context = new TaskCreateContext(command.ownerType(), command.ownerId(), command.organizationId(),
            command.subjectType(), command.subjectId());
        handler.validate(context, command.payload());
        assertThat(handler.capabilities().supportsManualRetry()).isFalse();
        assertThat(handler.classify(new RuntimeException(), null).isRetryable()).isFalse();
        assertThatThrownBy(() -> handler.validate(context, JSONObject.of("mode", "FULL", "url", "invalid")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.validate(new TaskCreateContext("USER", "2", null, "IPTV", "catalog"),
            command.payload())).isInstanceOf(IllegalArgumentException.class);
    }

    private void acquire() {
        when(locks.generateLockValue()).thenReturn("owner");
        when(locks.tryLock(CacheConstants.IPTV_SYNC_LOCK, "owner", 10, 1)).thenReturn(true);
    }
}
