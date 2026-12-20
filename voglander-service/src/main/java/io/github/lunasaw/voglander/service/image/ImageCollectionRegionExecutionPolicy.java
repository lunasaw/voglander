package io.github.lunasaw.voglander.service.image;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionDispatchStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore.RuleDO;

/** Fail-closed eligibility checked before queueing, leasing and capture. Never trusts public metadata. */
@Service
public class ImageCollectionRegionExecutionPolicy {
    private static final String IDENTIFIER = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}";
    private final ImageCollectionRegionDispatchStore dispatch;
    private final ImageCollectionRegionRuleStore rules;
    private final ImageCollectionRegionService regions;
    private final boolean enabled;

    @Autowired
    ImageCollectionRegionExecutionPolicy(ImageCollectionRegionDispatchStore dispatch, ImageCollectionRegionRuleStore rules,
        ImageCollectionRegionService regions, @Value("${voglander.image.region-rules.scheduler-enabled:false}") boolean enabled,
        @Value("${voglander.task.runtime-enabled:false}") boolean taskRuntimeEnabled,
        @Value("${voglander.task.enabled:true}") String master,
        @Value("${voglander.task.runtime-enabled:false}") String runtime) {
        // Preserve the existing boolean conversion for aliases outside the explicit false/true combination.
        this(dispatch, rules, regions, enabled, taskRuntimeEnabled
            && !("false".equalsIgnoreCase(master) && "true".equalsIgnoreCase(runtime)));
    }

    public ImageCollectionRegionExecutionPolicy(ImageCollectionRegionDispatchStore dispatch, ImageCollectionRegionRuleStore rules,
        ImageCollectionRegionService regions, boolean enabled, boolean taskRuntimeEnabled) {
        this(dispatch, rules, regions, enabled && taskRuntimeEnabled);
    }

    ImageCollectionRegionExecutionPolicy(ImageCollectionRegionDispatchStore dispatch, ImageCollectionRegionRuleStore rules,
        ImageCollectionRegionService regions, boolean enabled) {
        this.dispatch = dispatch;
        this.rules = rules;
        this.regions = regions;
        this.enabled = enabled;
    }

    public boolean enabled() { return enabled; }

    RuleDO validate(String ruleId, long revision, String deviceId, String channelId, long slot, long now) {
        if (!enabled || !supportedIdentity(deviceId, channelId)) throw revoked();
        RuleDO current = rules.find(1, ruleId);
        if (current == null || !current.enabled() || current.revision() != revision
            || !dispatch.ownerAuthorized(current.ownerId()) || currentSlot(now, current.intervalSeconds()) != slot
            || !dispatch.inventoryOnline(deviceId, channelId)) throw revoked();
        // Re-read current version and ancestry, never infer a region from numeric prefixes.
        regions.snapshot(deviceId, channelId, current.regionCode(), current.regionVersion());
        return current;
    }

    public void requireChild(String taskId, String markerRule, String deviceId, String channelId) {
        requireChild(taskId, markerRule, deviceId, channelId, System.currentTimeMillis());
    }

    void requireChild(String taskId, String markerRule, String deviceId, String channelId, long now) {
        if (!enabled || !supportedIdentity(deviceId, channelId)) throw revoked();
        var link = dispatch.link(taskId);
        if (link == null || !link.ruleId().equals(markerRule)
            || !link.deviceKey().equals(ImageCollectionRegionDispatchStore.exactKey(deviceId))
            || !link.channelKey().equals(ImageCollectionRegionDispatchStore.exactKey(channelId))) throw revoked();
        validate(link.ruleId(), link.revision(), deviceId, channelId, link.slotMs(), now);
    }

    public static long currentSlot(long now, int intervalSeconds) {
        long width = intervalSeconds * 1000L;
        return Math.floorDiv(now, width) * width;
    }

    static boolean supportedIdentity(String deviceId, String channelId) {
        return deviceId != null && deviceId.matches(IDENTIFIER) && channelId != null && channelId.matches(IDENTIFIER)
            && !StartupExampleIdentity.gbDevice(deviceId);
    }

    static ServiceException revoked() {
        return new ServiceException(ServiceExceptionEnum.IMAGE_PERMISSION_DENIED)
            .setDetailMessage("region rule capture is no longer authorized or eligible");
    }
}
