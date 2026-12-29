package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.image.ImagePromoteCommand;
import io.github.lunasaw.voglander.client.domain.image.ImageStageCommand;
import io.github.lunasaw.voglander.client.domain.image.StagedImage;
import io.github.lunasaw.voglander.client.domain.image.StoredImage;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.enums.image.ImageAssetSourceTypeEnum;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.image.ImageFinalKeyGenerator;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.image.VerifiedImage;
import lombok.extern.slf4j.Slf4j;

/** Stages, validates, promotes and registers the captured frame as a READY image asset. */
@Slf4j
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionImageAssetStoreNodeExecutor implements VisionNodeExecutor {
    private final ImageStorageService storage;
    private final ImageAssetManager assets;
    private final ImageValidationService validation;
    private final ImageProperties properties;
    private final Clock clock;

    @Autowired
    public VisionImageAssetStoreNodeExecutor(ImageStorageService storage, ImageAssetManager assets,
        ImageValidationService validation, ImageProperties properties) {
        this(storage, assets, validation, properties, Clock.systemUTC());
    }

    VisionImageAssetStoreNodeExecutor(ImageStorageService storage, ImageAssetManager assets,
        ImageValidationService validation, ImageProperties properties, Clock clock) {
        this.storage = storage;
        this.assets = assets;
        this.validation = validation;
        this.properties = properties;
        this.clock = clock;
    }

    @Override public String kind() { return "image.asset.store"; }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        Object value = input.values().get("snapshot");
        if (!(value instanceof VisionZlmSnapshotNodeExecutor.CapturedSnapshot captured)) {
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_IMAGE_ASSET_FAILED,
                "image.asset.store requires a captured snapshot");
        }
        String assetId = ImageConstant.ASSET_ID_PREFIX + UUID.randomUUID().toString().replace("-", "");
        StagedImage staged = null;
        String promotedKey = null;
        try (captured) {
            staged = stage(assetId, captured);
            VerifiedImage verified;
            try (InputStream stagedContent = storage.openStaged(staged.stagingKey())) {
                verified = validation.inspect(stagedContent, staged.fileSize(), null,
                    properties.getStorage().getMaxUploadBytes(), properties.getCollection().getMaxPixels());
            }
            LocalDateTime capturedAt = LocalDateTime.ofInstant(captured.content().capturedAt(),
                java.time.ZoneOffset.UTC);
            String finalKey = ImageFinalKeyGenerator.generate(assetId, capturedAt, verified.format());
            StoredImage stored = storage.promote(new ImagePromoteCommand(staged.stagingKey(), finalKey));
            promotedKey = stored.storageKey();
            ImageAssetDTO asset = new ImageAssetDTO();
            asset.setAssetId(assetId); asset.setAssetName(assetId);
            var config = properties.getStorage();
            asset.setStorageProvider(config.getProvider().toUpperCase(Locale.ROOT));
            if ("MINIO".equals(asset.getStorageProvider())) asset.setStorageBucket(config.getMinio().getBucket());
            else asset.setStorageNodeId(config.getWorkerNode());
            asset.setStorageKey(stored.storageKey()); asset.setContentType(verified.contentType());
            asset.setImageFormat(verified.format().name()); asset.setFileSize(verified.fileSize());
            asset.setWidth(verified.width()); asset.setHeight(verified.height());
            asset.setChecksumAlgorithm(ImageConstant.CHECKSUM_ALGORITHM); asset.setChecksum(staged.checksum());
            asset.setCapturedAt(capturedAt); asset.setOwnerType("VISION_PIPELINE");
            asset.setOwnerId(context.taskId()); asset.setRetentionPolicy("FRAME");
            // Image readers interpret expires_at in the server's local time zone.
            Instant now = clock.instant();
            asset.setExpiresAt(LocalDateTime.ofInstant(now.plusSeconds(context.frameTtlSeconds()), ZoneId.systemDefault()));
            ImageAssetSourceDTO source = new ImageAssetSourceDTO(); source.setAssetId(assetId);
            source.setSourceType(ImageAssetSourceTypeEnum.VISION_FRAME.name());
            source.setSourceSystem("VOGLANDER_VISION_RUNTIME"); source.setSourceEntityType("VISION_FRAME");
            source.setSourceEntityId(context.frameId()); source.setSourceTaskId(context.taskId());
            // source_execution_id is unique for single-shot image collection.
            // A continuous execution owns many frames, each identified by source_entity_id.
            source.setSourceMetadata(JSONObject.of("executionId", context.executionId(), "deviceId", context.source().deviceId(),
                "channelId", context.source().channelId(), "fencingToken", context.fencingToken()));
            assets.createWithSource(asset, source);
            promotedKey = null; // A subsequent lease cleanup failure cannot remove a registered frame.
            ImageAccessGrant grant = new ImageAccessGrant(assetId,
                "grant_" + UUID.randomUUID().toString().replace("-", ""),
                now.plusSeconds(Math.min(60, context.frameTtlSeconds())), context.fencingToken());
            return VisionNodeResult.success(Map.of("imageAssetRef", assetId, "grant", grant,
                "capturedAt", captured.content().capturedAt().toString()));
        } catch (IOException | RuntimeException failure) {
            if (promotedKey != null) compensate(assetId, promotedKey);
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_IMAGE_ASSET_FAILED,
                "image asset store failed");
        } finally {
            if (staged != null) {
                try { storage.discardStaged(staged.stagingKey()); } catch (Exception ignored) { }
            }
        }
    }

    /** Only replay the bounded capture before any promotion or database registration. */
    private StagedImage stage(String assetId, VisionZlmSnapshotNodeExecutor.CapturedSnapshot captured) throws IOException {
        long size = captured.content().contentLength();
        long limit = Math.min(properties.getStorage().getMaxUploadBytes(), 20L * 1024 * 1024);
        if (size > limit) throw new IOException("snapshot exceeds the runtime limit");
        byte[] bytes = captured.content().inputStream().readNBytes((int) size + 1);
        if (bytes.length != size) throw new IOException("incomplete snapshot");
        var command = new ImageStageCommand(assetId, properties.getStorage().getWorkerNode(), limit);
        try {
            return storage.stage(command, new ByteArrayInputStream(bytes));
        } catch (IOException temporary) {
            if (Thread.currentThread().isInterrupted() || temporary instanceof java.nio.file.FileAlreadyExistsException) {
                throw temporary;
            }
            return storage.stage(command, new ByteArrayInputStream(bytes));
        }
    }

    private void compensate(String assetId, String key) {
        // A transaction completion callback may fail after the registration has committed.
        try {
            if (assets.hasStorageReference(key, assetId)) return;
            if (storage.delete(key) || !storage.exists(key)) return;
        } catch (IOException | RuntimeException unavailable) {
            // A failed reference lookup is not permission to delete.
        }
        log.warn("Vision frame storage compensation unconfirmed asset={}", assetId);
    }
}
