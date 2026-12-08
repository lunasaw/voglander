package io.github.lunasaw.voglander.service.image;

import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionDispatchStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore;

@Component
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ImageCollectionRegionRuleScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(ImageCollectionRegionRuleScheduler.class);
    private static final int RULES_PER_POLL = 4;
    private static final int ATTEMPTS_PER_RULE = 8;
    private final ImageCollectionRegionExecutionPolicy policy;
    private final ImageCollectionRegionRuleStore rules;
    private final ImageCollectionRegionDispatchStore store;
    private final ImageCollectionRegionService regions;
    private final ImageCollectionRegionChildDispatch child;
    private final LongSupplier currentTime;

    @Autowired
    public ImageCollectionRegionRuleScheduler(ImageCollectionRegionExecutionPolicy policy, ImageCollectionRegionRuleStore rules,
        ImageCollectionRegionDispatchStore store, ImageCollectionRegionService regions, ImageCollectionRegionChildDispatch child) {
        this(policy, rules, store, regions, child, System::currentTimeMillis);
    }

    ImageCollectionRegionRuleScheduler(ImageCollectionRegionExecutionPolicy policy, ImageCollectionRegionRuleStore rules,
        ImageCollectionRegionDispatchStore store, ImageCollectionRegionService regions, ImageCollectionRegionChildDispatch child,
        LongSupplier currentTime) {
        this.policy = policy;
        this.rules = rules;
        this.store = store;
        this.regions = regions;
        this.child = child;
        this.currentTime = currentTime;
    }

    @Scheduled(fixedDelayString = "${voglander.image.region-rules.poll-ms:2000}")
    public void poll() {
        if (!policy.enabled()) return;
        for (String id : store.rulesForEvaluation(RULES_PER_POLL)) {
            try {
                evaluate(id);
            } catch (RuntimeException failure) {
                LOG.warn("Region collection rule evaluation failed: ruleId={}, exception={}", id,
                    failure.getClass().getSimpleName());
            }
        }
    }

    private void evaluate(String id) {
        var rule = rules.find(1, id);
        if (rule == null || !rule.enabled()) return;
        long now = currentTime.getAsLong();
        long slot = ImageCollectionRegionExecutionPolicy.currentSlot(now, rule.intervalSeconds());
        boolean eligible = false;
        try {
            if (!store.ownerAuthorized(rule.ownerId())) return;
            int attempts = 0;
            for (var camera : regions.boundCameras(rule.regionCode(), rule.regionVersion())) {
                if (!ImageCollectionRegionExecutionPolicy.supportedIdentity(camera.deviceId(), camera.channelId())
                    || !store.inventoryOnline(camera.deviceId(), camera.channelId())) continue;
                eligible = true;
                if (store.knownSlot(id, camera.deviceId(), camera.channelId(), slot)) continue;
                if (attempts++ >= ATTEMPTS_PER_RULE) break;
                try {
                    child.launch(rule, camera, slot);
                } catch (DuplicateKeyException concurrent) {
                    // Another replica won. Catch only after its transaction boundary.
                    if (!store.knownSlot(id, camera.deviceId(), camera.channelId(), slot)) throw concurrent;
                } catch (ServiceException rejected) {
                    LOG.debug("Region child not queued: ruleId={}, code={}", id, rejected.getCode());
                }
            }
        } catch (ServiceException noLongerValid) {
            LOG.debug("Region rule no longer eligible: ruleId={}, code={}", id, noLongerValid.getCode());
        } finally {
            // Use scan-start time: a slower old scan may not clobber a newer observation.
            store.evaluate(id, now, eligible);
        }
    }
}
