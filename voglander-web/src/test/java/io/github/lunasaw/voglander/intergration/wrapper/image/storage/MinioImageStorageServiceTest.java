package io.github.lunasaw.voglander.intergration.wrapper.image.storage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.domain.image.ImagePromoteCommand;
import io.github.lunasaw.voglander.client.domain.image.StagedImage;
import io.github.lunasaw.voglander.common.enums.image.ImageFormatEnum;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetCreateResultDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.image.*;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import io.minio.messages.Item;

class MinioImageStorageServiceTest {
    private final MinioClient client = mock(MinioClient.class);
    private final LocalImageStorageService staging = mock(LocalImageStorageService.class);
    private final MinioImageStorageService storage = new MinioImageStorageService(staging, client, "mock-bucket");
    private final ObjectWriteResponse write = mock(ObjectWriteResponse.class);
    private final Item item = mock(Item.class);
    private static final Instant MODIFIED = Instant.parse("2026-10-01T00:00:00Z");
    private String key;
    private boolean present;
    private boolean history;

    @BeforeEach
    void mockProvider() throws Exception {
        var missing = mock(ErrorResponseException.class);
        when(missing.errorResponse()).thenReturn(new ErrorResponse("NoSuchKey", "", "", "", "", "", ""));
        when(client.statObject(any())).thenThrow(missing);
        when(staging.stage(any(), any())).thenReturn(new StagedImage(".staging/part", 3, "checksum"));
        when(staging.stagedSize(any())).thenReturn(3L);
        when(staging.openStaged(any())).thenAnswer(call -> new ByteArrayInputStream(new byte[3]));
        when(write.versionId()).thenReturn("version-1");
        when(client.putObject(any())).thenAnswer(call -> {
            key = call.<PutObjectArgs>getArgument(0).object();
            present = true;
            return write;
        });
        when(item.objectName()).thenAnswer(call -> key);
        when(item.size()).thenReturn(3L);
        when(item.isLatest()).thenReturn(true);
        when(item.versionId()).thenReturn("version-1");
        when(item.lastModified()).thenReturn(MODIFIED.atZone(ZoneOffset.UTC));
        when(client.listObjects(any())).thenAnswer(call -> {
            ListObjectsArgs args = call.getArgument(0);
            assertEquals("mock-bucket", args.bucket());
            assertTrue(args.recursive());
            assertEquals(args.includeVersions() ? key : "images/", args.prefix());
            if (!present) return List.of();
            return history && args.includeVersions()
                ? List.of(new Result<>(item), new Result<>(item)) : List.of(new Result<>(item));
        });
        doAnswer(call -> {
            RemoveObjectArgs request = call.getArgument(0);
            if (request.versionId() == null) throw new IOException("initial compensation failed");
            assertEquals("mock-bucket", request.bucket());
            assertEquals(key, request.object());
            assertEquals("version-1", request.versionId());
            present = false;
            return null;
        }).when(client).removeObject(any());
    }

    @Test
    void onlyFinishedLosingUploadCanBeReclaimedAfterFullReport() throws Exception {
        var assets = mock(ImageAssetManager.class);
        var recorder = new ImageOrphanRecorder();
        var properties = new ImageProperties();
        properties.getStorage().setProvider("MINIO");
        properties.getStorage().getMinio().setBucket("mock-bucket");
        properties.getStorage().setReconciliationReportOnly(false);
        var reconciliation = new ImageStorageReconciliationService(storage, assets, properties, null,
            recorder, Clock.fixed(MODIFIED.plusSeconds(86401), ZoneOffset.UTC));
        var validation = mock(ImageValidationService.class);
        when(validation.inspect(any(), anyLong(), any(), anyLong(), anyLong()))
            .thenReturn(new VerifiedImage(ImageFormatEnum.JPEG, "image/jpeg", 3, 1, 1));
        when(validation.sanitizeOptionalFilename("a.jpg")).thenReturn("a.jpg");
        var ingest = new ImageIngestService(storage, validation, assets, properties, recorder);
        var winner = new ImageAssetDTO();
        winner.setOwnerType("USER");
        winner.setOwnerId("7");
        winner.setAssetId("img_winner");
        winner.setStorageKey("images/winner.jpg");
        winner.setAssetName("a.jpg");
        winner.setChecksum("checksum");
        var source = new ImageAssetSourceDTO();
        source.setAssetId(winner.getAssetId());
        source.setOriginalFilename("a.jpg");
        when(assets.createWithSource(any(), any())).thenAnswer(call -> {
            assertEquals(key, call.<ImageAssetDTO>getArgument(0).getStorageKey());
            // Promote completed, registration still pending across two scans of a very old object.
            for (int i = 0; i < 2; i++) assertEquals(1, reconciliation.reconcile().unregisteredObjects());
            verify(client, never()).removeObject(any());
            return new ImageAssetCreateResultDTO(false, winner, source);
        });
        var command = new ImageIngestCommand("USER", "7", null, "same-key", "a.jpg", "image/jpeg", "a.jpg");
        assertSame(winner, ingest.ingestUpload(command, new ByteArrayInputStream(new byte[3])));
        assertEquals(1, recorder.count());
        assertEquals(1, reconciliation.reconcile().unregisteredObjects());
        assertTrue(present);
        verify(client).removeObject(any());
        assertEquals(1, reconciliation.reconcile().unregisteredObjects());
        assertFalse(present);
        verify(assets).hasStorageReference(key, key.substring(key.lastIndexOf('/') + 1, key.lastIndexOf('.')));
        verify(client, times(2)).removeObject(any());
        assertEquals(0, reconciliation.reconcile().unregisteredObjects());
    }

    @Test
    void onlyObjectSpecificAbsenceCountsAsMissing() throws Exception {
        assertTrue(storage.missingForReconciliation("images/sample.jpg"));
        var ambiguous = mock(ErrorResponseException.class);
        when(ambiguous.errorResponse()).thenReturn(new ErrorResponse("NotFound", "", "", "", "", "", ""));
        doThrow(ambiguous).when(client).statObject(any());
        assertThrows(IOException.class, () -> storage.missingForReconciliation("images/sample.jpg"));
    }

    @Test
    void historyUnknownVersionsAndReplacementCannotRemoveAnyGeneration() throws Exception {
        var command = new ImagePromoteCommand(".staging/part", "images/test.jpg");
        var image = storage.promote(command);
        assertEquals(MODIFIED, storage.currentGenerationTime(image));
        assertFalse(new MinioImageStorageService(staging, client, "other").deleteGeneration(image, MODIFIED, () -> true));
        assertFalse(storage.deleteGeneration(image, MODIFIED, () -> false));
        history = true;
        assertFalse(storage.deleteGeneration(image, MODIFIED, () -> true));
        history = false;
        when(item.isDeleteMarker()).thenReturn(true);
        assertFalse(storage.deleteGeneration(image, MODIFIED, () -> true));
        when(item.isDeleteMarker()).thenReturn(false);
        when(item.versionId()).thenReturn("version-2");
        assertFalse(storage.deleteGeneration(image, MODIFIED, () -> true));
        for (String invalid : new String[] {null, "", "null"}) {
            when(write.versionId()).thenReturn(invalid);
            assertNull(storage.promote(command).generation());
        }
        verify(client, never()).removeObject(any());
    }
}
