package io.github.lunasaw.voglander.service.image;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionDispatchStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore.RuleDO;

@Service
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ImageCollectionRegionChildDispatch {
    private final TransactionTemplate transaction;
    private final ImageCollectionRegionDispatchStore store;
    private final ImageCollectionRegionExecutionPolicy policy;
    private final BiFunction<ImageCollectionCreateCommand, String, String> submit;
    private final LongSupplier currentTime;

    @Autowired
    public ImageCollectionRegionChildDispatch(PlatformTransactionManager transactions, ImageCollectionRegionDispatchStore store,
        ImageCollectionRegionExecutionPolicy policy, ImageCollectionApplicationService images) {
        this(transactions, store, policy, (request, ruleId) -> images.createRegionalChild(request, ruleId).getTaskId(),
            System::currentTimeMillis);
    }

    ImageCollectionRegionChildDispatch(PlatformTransactionManager transactions, ImageCollectionRegionDispatchStore store,
        ImageCollectionRegionExecutionPolicy policy, BiFunction<ImageCollectionCreateCommand, String, String> submit,
        LongSupplier currentTime) {
        this.transaction = new TransactionTemplate(transactions);
        this.store = store;
        this.policy = policy;
        this.submit = submit;
        this.currentTime = currentTime;
    }

    void launch(RuleDO expected, ImageCollectionRegionService.BoundCamera camera, long slot) {
        transaction.executeWithoutResult(tx -> {
            String device = camera.deviceId();
            String channel = camera.channelId();
            // First statement is a write, so SQLite cannot wedge on read-to-write upgrade.
            store.reserve(expected.ruleId(), device, channel, slot, expected.revision());
            RuleDO current = policy.validate(expected.ruleId(), expected.revision(), device, channel, slot, currentTime.getAsLong());
            String taskId = submit.apply(new ImageCollectionCreateCommand(current.taskName(), "ONCE", device, channel,
                null, null, null, ImageConstant.RETENTION_PERMANENT, "USER", Long.toString(current.ownerId()), null,
                childKey(current.ruleId(), device, channel, slot), current.regionCode(), current.regionVersion()), current.ruleId());
            store.finish(current.ruleId(), device, channel, slot, taskId);
        });
    }

    private static String childKey(String rule, String device, String channel, long slot) {
        try {
            String key = rule + '\n' + device + '\n' + channel + '\n' + slot;
            return "region:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(key.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
