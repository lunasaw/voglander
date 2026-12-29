package io.github.lunasaw.voglander.service.vision.runtime;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.common.enums.vision.VisionRetentionStatusEnum;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionFrameRetentionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionFrameRetentionManager.StorageScope;
import io.github.lunasaw.voglander.service.image.ImageLogSanitizer;
import lombok.extern.slf4j.Slf4j;

/** Independent fixed-delay maintenance jobs, owned and stopped by the application's scheduler. */
@Slf4j
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionFrameRetentionWorker implements SchedulingConfigurer {
    private final VisionFrameRetentionManager manager;
    private final ImageStorageService storage;
    private final StorageScope scope;
    private final Clock clock;

    @Autowired
    public VisionFrameRetentionWorker(VisionFrameRetentionManager manager, ImageStorageService storage,
        ImageProperties properties) {
        this(manager, storage, properties, Clock.systemDefaultZone());
    }

    VisionFrameRetentionWorker(VisionFrameRetentionManager manager, ImageStorageService storage,
        ImageProperties properties, Clock clock) {
        this.manager = manager;
        this.storage = storage;
        var config = properties.getStorage();
        this.scope = new StorageScope(config.getProvider().toUpperCase(Locale.ROOT), config.getWorkerNode(),
            config.getMinio().getBucket());
        this.clock = clock;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(this::retainEvidence, Duration.ofSeconds(5));
        registrar.addFixedDelayTask(this::cleanupExpired, Duration.ofSeconds(30));
    }

    void retainEvidence() {
        try {
            for (var request : manager.dueRequests(LocalDateTime.now(clock))) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    var result = manager.retain(request, LocalDateTime.now(clock));
                    if (result == VisionRetentionStatusEnum.PENDING || result == VisionRetentionStatusEnum.MANUAL) {
                        log.warn("VISION_ASSET_RETENTION_FAILED request={} status={}",
                            ImageLogSanitizer.identifier(request.id()), result);
                    }
                } catch (RuntimeException unavailable) {
                    log.warn("VISION_ASSET_RETENTION_FAILED request={} retry state unavailable",
                        ImageLogSanitizer.identifier(request.id()));
                }
            }
        } catch (RuntimeException unavailable) {
            log.warn("Vision retention request scan failed");
        }
    }

    void cleanupExpired() {
        try {
            for (var frame : manager.expiredFrames(scope, LocalDateTime.now(clock))) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    if (!manager.claimExpired(frame, scope, LocalDateTime.now(clock))) continue;
                    boolean removed = remove(frame.storageKey());
                    boolean recorded = manager.finishDeletion(frame, removed, LocalDateTime.now(clock));
                    if (!removed || !recorded) {
                        log.warn("VISION_FRAME_TTL_DELETE_FAILED asset={} recorded={}",
                            ImageLogSanitizer.identifier(frame.assetId()), recorded);
                    }
                } catch (RuntimeException unavailable) {
                    log.warn("Vision frame cleanup state unavailable asset={}", ImageLogSanitizer.identifier(frame.assetId()));
                }
            }
        } catch (RuntimeException unavailable) {
            log.warn("Vision frame expiry scan failed");
        }
    }

    private boolean remove(String key) {
        try {
            return storage.delete(key) || !storage.exists(key);
        } catch (IOException | RuntimeException providerFailure) {
            return false;
        }
    }
}
