package io.github.lunasaw.voglander.service.event;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.event.DeviceEventRetentionManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventRetentionManager.RetentionBatchResult;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.event.DeviceEventRetentionProperties.RetentionDaysState;
import lombok.extern.slf4j.Slf4j;

/**
 * Maintenance scheduler for {@code tb_event_signal} detail retention (Contract §16, D07, D09).
 * <p>
 * Never runs immediately at application startup ({@code initialDelayString} matches interval).
 * In Redis mode ({@code sse.type=redis}), acquires raw business key
 * {@code voglander:event:signal-retention} outside the batch loop, renews the lease across
 * batches before starting another batch, and releases explicitly in {@code finally}.
 * Never deletes rows and never emits SSE notifications.
 */
@Slf4j
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class DeviceEventSignalRetentionScheduler {

    public static final String LOCK_KEY = "voglander:event:signal-retention";
    private static final int MIN_LOCK_TTL_SECONDS = 60;

    public enum RunStatus {
        COMPLETED,
        PAUSED_UNSET,
        INVALID_CONFIG,
        SKIPPED_UNSAFE_DEPLOYMENT,
        SKIPPED_LOCK_CONTENTION,
        SKIPPED_REDIS_UNAVAILABLE,
        STOPPED_LEASE_LOST
    }

    public record RetentionRunResult(
        RunStatus status,
        int batchesExecuted,
        int totalCleared,
        int totalSkippedAlreadyCleared,
        int totalSkippedClockRollback,
        int totalSkippedNotEligible,
        boolean stoppedByTimeLimit
    ) {
        public static RetentionRunResult ofStatus(RunStatus status) {
            return new RetentionRunResult(status, 0, 0, 0, 0, 0, false);
        }
    }

    private final DeviceEventRetentionManager retentionManager;
    private final DeviceEventRetentionProperties properties;
    private final RedisLockUtil redisLockUtil;
    private final boolean redisMode;
    private final Clock clock;
    private final boolean singleNode;

    @Autowired
    public DeviceEventSignalRetentionScheduler(DeviceEventRetentionManager retentionManager,
                                               DeviceEventRetentionProperties properties,
                                               Optional<RedisLockUtil> redisLockUtil,
                                               @Value("${sse.type:local}") String sseType,
                                               @Value("${voglander.event.deployment-mode:single-node}") String deploymentMode) {
        this(retentionManager, properties, redisLockUtil.orElse(null), "redis".equalsIgnoreCase(sseType),
            Clock.systemUTC(), "single-node".equalsIgnoreCase(deploymentMode));
    }

    public DeviceEventSignalRetentionScheduler(DeviceEventRetentionManager retentionManager,
                                               DeviceEventRetentionProperties properties,
                                               RedisLockUtil redisLockUtil,
                                               String sseType) {
        this(retentionManager, properties, redisLockUtil, "redis".equalsIgnoreCase(sseType), Clock.systemUTC());
    }

    public DeviceEventSignalRetentionScheduler(DeviceEventRetentionManager retentionManager,
                                               DeviceEventRetentionProperties properties,
                                               RedisLockUtil redisLockUtil,
                                               boolean redisMode,
                                               Clock clock) {
        this(retentionManager, properties, redisLockUtil, redisMode, clock, true);
    }

    private DeviceEventSignalRetentionScheduler(DeviceEventRetentionManager retentionManager,
                                                DeviceEventRetentionProperties properties,
                                                RedisLockUtil redisLockUtil,
                                                boolean redisMode,
                                                Clock clock,
                                                boolean singleNode) {
        this.singleNode = singleNode;
        this.retentionManager = Objects.requireNonNull(retentionManager, "retentionManager must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.redisLockUtil = redisLockUtil;
        this.redisMode = redisMode;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Scheduled(
        initialDelayString = "${voglander.event.signal-detail-retention-interval:15m}",
        fixedDelayString = "${voglander.event.signal-detail-retention-interval:15m}"
    )
    public void cleanupExpiredSignalDetails() {
        runOnce();
    }

    public RetentionRunResult runOnce() {
        RetentionDaysState daysState = properties.retentionDaysState();
        if (daysState instanceof RetentionDaysState.Unset) {
            return RetentionRunResult.ofStatus(RunStatus.PAUSED_UNSET);
        }
        if (daysState instanceof RetentionDaysState.Invalid invalid) {
            log.error("Invalid voglander.event.signal-detail-retention-days='{}'; pausing signal-detail cleanup",
                invalid.rawValue());
            return RetentionRunResult.ofStatus(RunStatus.INVALID_CONFIG);
        }
        int retentionDays = ((RetentionDaysState.Valid) daysState).days();

        if (!properties.isIntervalValid()) {
            log.error("Invalid voglander.event.signal-detail-retention-interval='{}'; must be a positive duration",
                properties.getSignalDetailRetentionInterval());
            return RetentionRunResult.ofStatus(RunStatus.INVALID_CONFIG);
        }
        if (!properties.isBatchSizeValid()) {
            log.error("Invalid voglander.event.signal-detail-retention-batch-size={}; must be >= 1",
                properties.getSignalDetailRetentionBatchSize());
            return RetentionRunResult.ofStatus(RunStatus.INVALID_CONFIG);
        }
        if (!properties.isMaxDurationValid()) {
            log.error("Invalid voglander.event.signal-detail-retention-max-duration='{}'; must be a positive duration",
                properties.getSignalDetailRetentionMaxDuration());
            return RetentionRunResult.ofStatus(RunStatus.INVALID_CONFIG);
        }

        Instant now = clock.instant();
        Instant cutoff;
        try {
            cutoff = now.minus(retentionDays, ChronoUnit.DAYS);
            if (cutoff.atZone(ZoneOffset.UTC).getYear() < 1) {
                log.error("Configured voglander.event.signal-detail-retention-days={} underflows year 0001",
                    retentionDays);
                return RetentionRunResult.ofStatus(RunStatus.INVALID_CONFIG);
            }
        } catch (RuntimeException ex) {
            log.error("Configured voglander.event.signal-detail-retention-days={} cannot compute UTC cutoff",
                retentionDays, ex);
            return RetentionRunResult.ofStatus(RunStatus.INVALID_CONFIG);
        }

        int batchSize = properties.getSignalDetailRetentionBatchSize();
        Duration maxDuration = properties.getSignalDetailRetentionMaxDuration();

        if (!redisMode) {
            if (!singleNode) {
                log.warn("Skipping event detail cleanup: multi-node deployment requires a Redis lease even with SSE disabled");
                return RetentionRunResult.ofStatus(RunStatus.SKIPPED_UNSAFE_DEPLOYMENT);
            }
            return executeBatches(now, cutoff, batchSize, maxDuration, null, 0);
        }

        if (redisLockUtil == null) {
            log.error("Redis mode enabled (sse.type=redis) but RedisLockUtil is unavailable; skipping signal-detail cleanup");
            return RetentionRunResult.ofStatus(RunStatus.SKIPPED_REDIS_UNAVAILABLE);
        }

        int lockTtlSeconds = MIN_LOCK_TTL_SECONDS;
        RedisLockUtil.WriteLock lock = redisLockUtil.tryAcquireBusinessKey(LOCK_KEY, lockTtlSeconds);
        if (lock == null) {
            log.debug("Skipped device event signal-detail retention round: lock {} held by another node", LOCK_KEY);
            return RetentionRunResult.ofStatus(RunStatus.SKIPPED_LOCK_CONTENTION);
        }
        try {
            return executeBatches(now, cutoff, batchSize, maxDuration, lock, lockTtlSeconds);
        } finally {
            lock.close();
        }
    }

    private RetentionRunResult executeBatches(Instant now, Instant cutoff, int batchSize, Duration maxDuration,
                                              RedisLockUtil.WriteLock lock, int lockTtlSeconds) {
        Instant roundStarted = now;
        int batchesExecuted = 0;
        int totalCleared = 0;
        int totalSkippedAlreadyCleared = 0;
        int totalSkippedClockRollback = 0;
        int totalSkippedNotEligible = 0;
        boolean stoppedByTimeLimit = false;
        RunStatus finalStatus = RunStatus.COMPLETED;

        while (true) {
            RetentionBatchResult batch = retentionManager.clearSignalDetailsBatch(now, cutoff, batchSize);
            batchesExecuted++;
            totalCleared += batch.cleared();
            totalSkippedAlreadyCleared += batch.skippedAlreadyCleared();
            totalSkippedClockRollback += batch.skippedClockRollback();
            totalSkippedNotEligible += batch.skippedNotEligible();

            if (batch.selected() < batchSize) {
                break;
            }
            if (batch.cleared() == 0 && batch.skippedAlreadyCleared() == 0) {
                break;
            }

            Instant afterBatch = clock.instant();
            if (Duration.between(roundStarted, afterBatch).compareTo(maxDuration) >= 0) {
                stoppedByTimeLimit = true;
                break;
            }

            if (lock != null && !lock.renew(lockTtlSeconds)) {
                log.warn("Lost Redis lock {} during device event signal-detail retention; stopping after committed batch",
                    LOCK_KEY);
                finalStatus = RunStatus.STOPPED_LEASE_LOST;
                break;
            }
        }

        if (totalCleared > 0 || totalSkippedClockRollback > 0 || stoppedByTimeLimit) {
            log.info("Device event signal-detail retention round finished: status={}, batches={}, cleared={}, "
                    + "skippedAlreadyCleared={}, skippedClockRollback={}, skippedNotEligible={}, stoppedByTimeLimit={}",
                finalStatus, batchesExecuted, totalCleared, totalSkippedAlreadyCleared,
                totalSkippedClockRollback, totalSkippedNotEligible, stoppedByTimeLimit);
        }

        return new RetentionRunResult(
            finalStatus, batchesExecuted, totalCleared, totalSkippedAlreadyCleared,
            totalSkippedClockRollback, totalSkippedNotEligible, stoppedByTimeLimit);
    }
}
