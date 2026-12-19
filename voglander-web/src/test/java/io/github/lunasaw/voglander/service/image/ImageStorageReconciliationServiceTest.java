package io.github.lunasaw.voglander.service.image;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.domain.image.StoredImage;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;

class ImageStorageReconciliationServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-01T00:00:00Z");
    private static final Instant OLD = NOW.minus(Duration.ofHours(24)).minusNanos(1);
    private static final String ID = "img_" + "a".repeat(32);
    private static final String KEY = "images/2026/09/29/" + ID + ".jpg";
    private final StoredImage upload = new StoredImage(KEY, 3, mock(StoredImage.Generation.class));
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final ImageAssetManager assets = mock(ImageAssetManager.class);
    private final ImageProperties properties = new ImageProperties();
    private final ImageOrphanRecorder recorder = new ImageOrphanRecorder();
    private final ImageDomainMetrics metrics = mock(ImageDomainMetrics.class);
    private final Clock clock = mock(Clock.class);

    private ImageStorageReconciliationService service() {
        when(clock.instant()).thenReturn(NOW);
        return new ImageStorageReconciliationService(storage, assets, properties, metrics, recorder, clock);
    }

    private ImageStorageReconciliationService cleanup() throws Exception {
        properties.getStorage().setReconciliationReportOnly(false);
        recorder.abandonedUpload(upload, ID);
        when(storage.listFinalKeys()).thenReturn(Set.of(KEY));
        when(storage.currentGenerationTime(upload)).thenReturn(OLD);
        when(storage.deleteGeneration(eq(upload), eq(OLD), any()))
            .thenAnswer(call -> call.<BooleanSupplier>getArgument(2).getAsBoolean());
        return service();
    }

    private static ImageAssetDTO row(String key, String status) {
        var row = new ImageAssetDTO();
        row.setStatus(status);
        row.setStorageKey(key);
        row.setStorageProvider("LOCAL");
        return row;
    }

    private void inventory(ImageAssetDTO... rows) {
        doAnswer(call -> {
            List.of(rows).forEach(call.<Consumer<ImageAssetDTO>>getArgument(0));
            return null;
        }).when(assets).visitStorageInventory(any());
    }

    @Test
    void reconcile_shouldReportStagingUnregisteredAndMissingWithoutDeletingByDefault() throws Exception {
        inventory(row("images/1.jpg", "AVAILABLE"));
        when(storage.sweepStaging(Duration.ofHours(1))).thenReturn(2);
        when(storage.listFinalKeys()).thenReturn(Set.of(KEY, "images/vision/other.jpg", "other/key"));
        when(storage.missingForReconciliation("images/1.jpg")).thenReturn(true);
        recorder.abandonedUpload(upload, ID);
        when(storage.currentGenerationTime(upload)).thenReturn(OLD);
        var service = service();
        service.reconcile();
        var report = service.reconcile();
        assertEquals(2, report.expiredStaging());
        assertEquals(1, report.unregisteredObjects());
        assertEquals(1, report.missingAssets());
        verify(metrics, times(2)).reconciliation("MISSING", 1);
        verify(metrics, times(2)).reconciliation("UNREGISTERED", 1);
        verify(storage, times(2)).listFinalKeys();
        verify(storage, never()).delete(any());
        verify(storage, never()).deleteGeneration(any(), any(), any());
    }

    @Test
    void allStatesProtectButOnlyAvailableCurrentObjectsCountAsMissing() throws Exception {
        var service = cleanup();
        var node = row("images/node", "AVAILABLE");
        node.setStorageNodeId("other");
        var bucket = row("images/bucket", "AVAILABLE");
        bucket.setStorageBucket("other");
        var remote = row("images/remote", "AVAILABLE");
        remote.setStorageProvider("MINIO");
        var missing = row("images/missing", "AVAILABLE");
        inventory(row(KEY, "DELETED"), row("images\\./held", "UNKNOWN"), row("images/gone", "DELETING"),
            row("images/retry", "DELETE_FAILED"), node, remote, bucket, missing, missing);
        when(storage.listFinalKeys()).thenReturn(Set.of(KEY, "images/held", "images/late"));
        when(assets.registeredStorageKeys(Set.of("images/late"))).thenReturn(Set.of("images/late"));
        when(storage.missingForReconciliation(any())).thenReturn(true);
        var report = service.reconcile();
        assertEquals(0, report.unregisteredObjects());
        assertEquals(1, report.missingAssets());
        verify(storage).missingForReconciliation("images/missing");
        verify(storage, times(1)).missingForReconciliation(any());
        properties.getStorage().setProvider("MINIO");
        properties.getStorage().getMinio().setBucket("owned");
        remote.setStorageBucket("owned");
        assertEquals(1, service.reconcile().missingAssets());
        verify(storage).missingForReconciliation("images/remote");
        verify(storage, never()).currentGenerationTime(any());
    }

    @Test
    void strictAgePreviousReportClockAndRestartGuardConditionalDeletion() throws Exception {
        var service = cleanup();
        service.reconcile();
        verify(storage, never()).deleteGeneration(any(), any(), any());
        service = service();
        service.reconcile();
        when(clock.instant()).thenReturn(NOW.minusNanos(1), NOW.minusNanos(1), NOW);
        service.reconcile();
        service.reconcile();
        verify(storage, never()).deleteGeneration(any(), any(), any());
        service.reconcile();
        verify(storage, never()).deleteGeneration(any(), any(), any());
        service.reconcile();
        verify(assets).hasStorageReference(KEY, ID);
        verify(storage).deleteGeneration(eq(upload), eq(OLD), any());
        assertTrue(recorder.abandonedUploads().isEmpty());
        verify(storage, never()).delete(any());
    }

    @Test
    void exactDayRecentAndFutureTimesStayReportOnly() throws Exception {
        var service = cleanup();
        for (Instant modified : List.of(OLD.plusNanos(1), NOW.minusSeconds(10), NOW.plusSeconds(60))) {
            when(storage.currentGenerationTime(upload)).thenReturn(modified);
            service.reconcile();
            service.reconcile();
        }
        verify(storage, never()).deleteGeneration(any(), any(), any());
    }

    @Test
    void lossOfBoundedReceiptLeavesPreviouslyReportedObjectUntouched() throws Exception {
        var service = cleanup();
        service.reconcile();
        for (int i = 0; i < 1024; i++) {
            recorder.abandonedUpload(new StoredImage("images/later" + i, 3, upload.generation()), "img_" + i);
        }
        assertEquals(1024, recorder.abandonedUploads().size());
        assertEquals(1, service.reconcile().unregisteredObjects());
        verify(storage, never()).deleteGeneration(any(), any(), any());
    }

    @Test
    void incompleteScansInvalidateEligibilityAndKeepLastCompleteReport() throws Exception {
        var service = cleanup();
        var report = service.reconcile();
        doThrow(new IllegalStateException()).doNothing().when(assets).visitStorageInventory(any());
        assertThrows(IllegalStateException.class, service::reconcile);
        when(storage.listFinalKeys()).thenThrow(new IOException()).thenReturn(Set.of(KEY));
        assertThrows(IOException.class, service::reconcile);
        assertSame(report, service.lastReport());
        verify(metrics).reconciliation("UNREGISTERED", 1);
        service.reconcile();
        verify(storage, never()).deleteGeneration(any(), any(), any());
        when(assets.hasStorageReference(KEY, ID)).thenReturn(true);
        service.reconcile();
        assertTrue(recorder.abandonedUploads().isEmpty());
        verify(assets).hasStorageReference(KEY, ID);
    }

    @Test
    void unknownWriteOutcomeOrReplacementNeverAuthorizesRemoval() throws Exception {
        var service = cleanup();
        service.reconcile();
        when(storage.currentGenerationTime(upload)).thenReturn(null);
        recorder.record("INGEST_COMPENSATION_DELETE_FAILED", KEY);
        service.reconcile();
        service.reconcile();
        assertTrue(recorder.abandonedUploads().isEmpty());
        verify(storage, never()).deleteGeneration(any(), any(), any());
        verify(storage, never()).delete(any());
    }

    @Test
    void failuresNeverFallBackToUnconditionalDelete() throws Exception {
        var service = cleanup();
        when(assets.hasStorageReference(KEY, ID)).thenThrow(new IllegalStateException()).thenReturn(false);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            assertTrue(call.<BooleanSupplier>getArgument(2).getAsBoolean());
            if (attempts.incrementAndGet() == 1) throw new IOException();
            return false;
        }).when(storage).deleteGeneration(eq(upload), eq(OLD), any());
        for (int i = 0; i < 4; i++) assertEquals(1, service.reconcile().unregisteredObjects());
        assertEquals(2, attempts.get());
        verify(storage, never()).delete(any());
    }
}
