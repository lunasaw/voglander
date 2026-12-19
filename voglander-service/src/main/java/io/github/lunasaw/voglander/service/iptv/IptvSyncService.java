package io.github.lunasaw.voglander.service.iptv;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.constant.CacheConstants;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Trigger;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.util.Assert;

import java.time.LocalDateTime;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "iptv.api.enable", havingValue = "true")
public class IptvSyncService {
    public enum Status { ACCEPTED, BUSY, DISABLED }

    public record Submission(Status status, Long logId) {}

    private static final Submission BUSY = new Submission(Status.BUSY, null);
    private final LongTaskHandlerRegistry handlers;
    private final RedisLockUtil locks;
    private final BizTaskCreateService creator;
    private final IptvSyncLogManager logs;
    private final TransactionOperations transactions;

    @Transactional(propagation = Propagation.NEVER)
    public Submission manual(Mode mode) {
        return submit(mode, Trigger.MANUAL, null);
    }

    @Transactional(propagation = Propagation.NEVER)
    public Submission scheduled(Mode mode, LocalDateTime slot) {
        Assert.notNull(slot, "调度时间不能为空");
        return submit(mode, Trigger.SCHEDULED, slot.withNano(0));
    }

    private Submission submit(Mode mode, Trigger trigger, LocalDateTime slot) {
        Assert.notNull(mode, "同步模式不能为空");
        // Only a running task engine registers the worker for this domain.
        if (!handlers.contains(TaskConstant.IPTV_SYNC)) {
            return new Submission(Status.DISABLED, null);
        }
        String token = locks.generateLockValue();
        if (Thread.currentThread().isInterrupted()
            || !Boolean.TRUE.equals(locks.tryLock(CacheConstants.IPTV_SYNC_LOCK, token, 10, 1))) {
            return BUSY;
        }
        try {
            if (Thread.currentThread().isInterrupted()) {
                return BUSY;
            }
            logs.recover();
            if (logs.hasActive() || (slot != null && logs.scheduled(slot))) {
                return BUSY;
            }
            // The unique active slot and scheduled instant survive process death and Redis ownership changes.
            return transactions.execute(status -> accept(mode, trigger, slot));
        } catch (DuplicateKeyException conflict) {
            if (logs.hasActive() || (slot != null && logs.scheduled(slot))) {
                return BUSY;
            }
            throw conflict;
        } finally {
            locks.unLock(CacheConstants.IPTV_SYNC_LOCK, token);
        }
    }

    private Submission accept(Mode mode, Trigger trigger, LocalDateTime slot) {
        String key = slot == null ? "manual-" + UUID.randomUUID() : "cron-" + slot;
        var command = new TaskCreateCommand(TaskConstant.IPTV_SYNC, "IPTV 目录同步", null, "ONCE",
            null, null, null, JSONObject.of("mode", mode.name()), 1, "IPTV_CATALOG", "IPTV", "catalog",
            trigger == Trigger.MANUAL ? "USER" : "SYSTEM", trigger == Trigger.MANUAL ? "1" : "iptv", null, key, 1);
        var result = creator.createResult(command);
        if (!result.isCreated()) {
            return BUSY;
        }
        long id = logs.reserve(result.getAcceptedTask().getTaskId(), result.getAcceptedFirstExecution().getExecutionId(),
            mode, trigger, slot);
        return new Submission(Status.ACCEPTED, id);
    }
}
