package io.github.lunasaw.voglander.service.vision.runtime.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.github.lunasaw.voglander.client.domain.image.ImagePromoteCommand;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.domain.image.StagedImage;
import io.github.lunasaw.voglander.client.domain.image.StoredImage;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.image.ImageFormatEnum;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.image.CaptureStreamLease;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.image.VerifiedImage;

class VisionImageAssetStoreNodeExecutorTest {
    private static final Instant NOW = Instant.parse("2026-12-29T03:04:05Z");
    private static final VisionNodeExecutionContext.Source SOURCE = new VisionNodeExecutionContext.Source("device", "channel");
    private static final VisionNodeExecutionContext.Orchestration PLAN =
        new VisionNodeExecutionContext.Orchestration("release", "a".repeat(64));
    private final ImageProperties properties = new ImageProperties();
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final ImageAssetManager assets = mock(ImageAssetManager.class);
    private final ImageValidationService validation = mock(ImageValidationService.class);

    @Test
    void legacyContextDefaultsToFifteenMinutes() throws Exception {
        var context = new VisionNodeExecutionContext("task", "execution", 1, "frame", NOW, SOURCE, PLAN, 7, Set.of());
        ImageAssetDTO asset = store(context, 60);
        assertEquals(LocalDateTime.ofInstant(NOW.plusSeconds(900), ZoneId.systemDefault()), asset.getExpiresAt());
        assertEquals("LOCAL", asset.getStorageProvider());
        assertEquals("local", asset.getStorageNodeId());
    }

    @Test
    void taskTtlCapsGrantAndPreservesProviderIdentity() throws Exception {
        properties.getStorage().setProvider("MINIO");
        properties.getStorage().getMinio().setBucket("frames");
        var context = new VisionNodeExecutionContext("task", "execution", 1, "frame", NOW, SOURCE, PLAN, 7, Set.of(), 8);
        ImageAssetDTO asset = store(context, 8);
        assertEquals(LocalDateTime.ofInstant(NOW.plusSeconds(8), ZoneId.systemDefault()), asset.getExpiresAt());
        assertEquals("MINIO", asset.getStorageProvider());
        assertEquals("frames", asset.getStorageBucket());
    }

    @Test
    void rejectsNonPositiveTtl() {
        assertThrows(IllegalArgumentException.class, () ->
            new VisionNodeExecutionContext("task", "execution", 1, "frame", NOW, SOURCE, PLAN, 7, Set.of(), 0));
    }

    @Test
    void transientStagingFailureReplaysExactlyTheOriginalBytesAndRegistersOnce() throws Exception {
        var attempts = new java.util.ArrayList<Integer>();
        when(storage.stage(any(), any())).thenAnswer(call -> {
            var bytes = call.<InputStream>getArgument(1).readAllBytes();
            org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {1}, bytes);
            attempts.add(bytes.length);
            if (attempts.size() == 1) throw new IOException("temporary failure after consuming the stream");
            return new StagedImage("staging", 1, "checksum");
        });
        var context = new VisionNodeExecutionContext("task", "execution", 1, "frame", NOW, SOURCE, PLAN, 7, Set.of());
        assertTrue(execute(context).success());
        verify(storage, times(2)).stage(any(), any());
        verify(assets).createWithSource(any(), any());
    }

    @Test
    void truncatedCaptureIsClosedAndCannotBecomeAnAsset() throws Exception {
        var lease = mock(CaptureStreamLease.class);
        var snapshot = new SnapshotContent(new ByteArrayInputStream(new byte[]{1}), 2, NOW, () -> {});
        var captured = new VisionZlmSnapshotNodeExecutor.CapturedSnapshot(lease, snapshot);
        var node = new VisionImageAssetStoreNodeExecutor(storage, assets, validation, properties);
        var context = new VisionNodeExecutionContext("task", "execution", 1, "frame", NOW, SOURCE, PLAN, 7, Set.of());
        var result = node.execute(context, new VisionNodeInput(Map.of("snapshot", captured), Map.of()));
        assertEquals(VisionStableErrorCode.VISION_IMAGE_ASSET_FAILED, result.errorCode());
        verify(lease).close();
        verify(storage, never()).stage(any(), any());
        verify(assets, never()).createWithSource(any(), any());
    }

    @Test
    void failedPromotionNeverDeletesAnExistingObject() throws Exception {
        doThrow(new FileAlreadyExistsException("other")).when(storage).promote(any());
        assertStoreFailed();
        verify(storage, never()).delete(any());
    }

    @Test
    void ambiguousRegistrationCannotDeleteAReferencedFrame() throws Exception {
        when(assets.createWithSource(any(), any())).thenThrow(new IllegalStateException());
        when(assets.hasStorageReference(any(), any())).thenReturn(true);
        assertStoreFailed();
        verify(storage, never()).delete(any());
    }

    @Test
    void unreferencedPromotedObjectIsCompensated() throws Exception {
        when(assets.createWithSource(any(), any())).thenThrow(new IllegalStateException());
        when(storage.delete(any())).thenReturn(true);
        assertStoreFailed();
        var command = ArgumentCaptor.forClass(ImagePromoteCommand.class);
        verify(storage).promote(command.capture());
        verify(storage).delete(command.getValue().finalKey());
    }

    private void assertStoreFailed() throws Exception {
        var context = new VisionNodeExecutionContext("task", "execution", 1, "frame", NOW, SOURCE, PLAN, 7, Set.of());
        assertEquals(VisionStableErrorCode.VISION_IMAGE_ASSET_FAILED, execute(context).errorCode());
    }

    @BeforeEach
    void prepare() throws Exception {
        when(storage.stage(any(), any())).thenReturn(new StagedImage("staging", 1, "checksum"));
        when(storage.openStaged("staging")).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(validation.inspect(any(), anyLong(), isNull(), anyLong(), anyLong()))
            .thenReturn(new VerifiedImage(ImageFormatEnum.JPEG, "image/jpeg", 1, 1, 1));
        when(storage.promote(any())).thenAnswer(call -> new StoredImage(call.<ImagePromoteCommand>getArgument(0).finalKey(), 1));
    }

    private VisionNodeResult execute(VisionNodeExecutionContext context) throws Exception {
        var lease = mock(CaptureStreamLease.class);
        var snapshot = new SnapshotContent(new ByteArrayInputStream(new byte[]{1}), 1, NOW, () -> {});
        var captured = new VisionZlmSnapshotNodeExecutor.CapturedSnapshot(lease, snapshot);
        var node = new VisionImageAssetStoreNodeExecutor(storage, assets, validation, properties, Clock.fixed(NOW, ZoneOffset.UTC));
        var result = node.execute(context, new VisionNodeInput(Map.of("snapshot", captured), Map.of()));

        verify(lease).close();
        verify(storage).discardStaged("staging");
        return result;
    }

    private ImageAssetDTO store(VisionNodeExecutionContext context, int grantSeconds) throws Exception {
        var result = execute(context);
        assertTrue(result.success());
        var asset = ArgumentCaptor.forClass(ImageAssetDTO.class);
        var source = ArgumentCaptor.forClass(ImageAssetSourceDTO.class);
        verify(assets).createWithSource(asset.capture(), source.capture());
        assertEquals(asset.getValue().getAssetId(), result.value("imageAssetRef"));
        assertEquals("FRAME", asset.getValue().getRetentionPolicy());
        assertEquals("VISION_PIPELINE", asset.getValue().getOwnerType());
        assertEquals("task", asset.getValue().getOwnerId());
        assertEquals("VISION_FRAME", source.getValue().getSourceType());
        assertEquals("task", source.getValue().getSourceTaskId());
        assertEquals("frame", source.getValue().getSourceEntityId());
        assertEquals("execution", source.getValue().getSourceMetadata().getString("executionId"));
        assertEquals(NOW.plusSeconds(grantSeconds), ((ImageAccessGrant) result.value("grant")).expiresAt());
        return asset.getValue();
    }
}
