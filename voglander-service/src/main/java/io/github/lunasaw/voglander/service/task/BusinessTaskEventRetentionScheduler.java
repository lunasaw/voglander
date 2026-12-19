package io.github.lunasaw.voglander.service.task;

import java.time.Clock;
import java.time.LocalDateTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.manager.DeviceExportManager;
import io.github.lunasaw.voglander.manager.service.BizTaskEventRetentionService;
import lombok.extern.slf4j.Slf4j;

/**
 * Retains events and private exports independently of business-task creation or dispatch.
 */
@Slf4j
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class BusinessTaskEventRetentionScheduler {

    private final BizTaskEventRetentionService retentionService;
    private final BusinessTaskProperties properties;
    private final Clock clock;

    @Autowired
    private DeviceExportManager deviceExports;

    @Autowired
    public BusinessTaskEventRetentionScheduler(BizTaskEventRetentionService retentionService,
        BusinessTaskProperties properties) {
        this(retentionService, properties, Clock.systemDefaultZone());
    }

    BusinessTaskEventRetentionScheduler(BizTaskEventRetentionService retentionService,
        BusinessTaskProperties properties, Clock clock) {
        this.retentionService = retentionService;
        this.properties = properties;
        this.clock = clock;
    }

    /** Private files must expire even when event cleanup or new submissions are disabled. */
    @Scheduled(initialDelay = 3_600_000, fixedDelay = 3_600_000)
    public void cleanupDeviceExports() {
        deviceExports.deleteExpired();
    }

    @Scheduled(fixedDelayString = "${voglander.task.event-cleanup-interval-ms:3600000}")
    public void cleanup() {
        cleanup(LocalDateTime.now(clock));
    }

    int cleanup(LocalDateTime now) {
        if (!properties.isEventRetentionEnabled()) {
            return 0;
        }
        LocalDateTime cutoff = now.minusDays(properties.getEventRetentionDays());
        int deleted = retentionService.deleteBefore(cutoff, properties.getEventCleanupBatchSize());
        if (deleted > 0) {
            log.info("Business-task event retention cleanup removed {} rows before {}", deleted, cutoff);
        }
        return deleted;
    }
}
