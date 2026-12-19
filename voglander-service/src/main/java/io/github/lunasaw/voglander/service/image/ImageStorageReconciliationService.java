package io.github.lunasaw.voglander.service.image;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.image.ImageOrphanRecorder.AbandonedUpload;
import lombok.extern.slf4j.Slf4j;

/**
 * Provider/DB inventory reconciliation. Permanent objects are report-only by
 * default; registered assets are never deleted by this process.
 */
@Service
@Slf4j
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ImageStorageReconciliationService {
    private record Observation(AbandonedUpload upload, Instant modified) {}

    private final ImageOrphanRecorder recorder;
    private final Clock clock;
    private Map<String, Observation> reported = Map.of();
    private Instant lastScan = Instant.EPOCH;
    private final ImageStorageService storage;
    private final ImageAssetManager assetManager;
    private final ImageProperties properties;
    private final ImageDomainMetrics metrics;
    private volatile ImageStorageReconciliationReport lastReport = new ImageStorageReconciliationReport(0, 0, 0);

    public ImageStorageReconciliationService(ImageStorageService storage, ImageAssetManager assetManager,
        ImageProperties properties) {
        this(storage, assetManager, properties, null);
    }

    public ImageStorageReconciliationService(ImageStorageService storage, ImageAssetManager assetManager,
        ImageProperties properties, ImageDomainMetrics metrics) {
        this(storage, assetManager, properties, metrics, new ImageOrphanRecorder());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ImageStorageReconciliationService(ImageStorageService storage, ImageAssetManager assetManager,
        ImageProperties properties, ImageDomainMetrics metrics, ImageOrphanRecorder recorder) {
        this(storage, assetManager, properties, metrics, recorder, Clock.systemUTC());
    }

    public ImageStorageReconciliationService(ImageStorageService storage, ImageAssetManager assetManager,
        ImageProperties properties, ImageDomainMetrics metrics, ImageOrphanRecorder recorder, Clock clock) {
        this.recorder = recorder;
        this.clock = clock;
        this.storage = storage;
        this.assetManager = assetManager;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${voglander.image.storage.reconciliation-interval-ms:3600000}")
    public void scheduledReconcile() {
        try {
            reconcile();
        } catch (Exception exception) {
            log.error("Image storage reconciliation failed: type={}", exception.getClass().getSimpleName());
        }
    }

    public synchronized ImageStorageReconciliationReport reconcile() throws IOException {
        var previous = reported;
        reported = Map.of(); // an interrupted scan breaks continuity
        int staging = storage.sweepStaging(properties.getStorage().getStagingTtl());
        if (metrics != null) metrics.reconciliation("STAGING", staging);
        var proofs = recorder.abandonedUploads();
        Set<String> objects = storage.listFinalKeys();
        Set<String> unregistered = new HashSet<>();
        for (String key : objects) if (ordinary(key)) unregistered.add(key);
        Set<String> absent = new HashSet<>();
        assetManager.visitStorageInventory(asset -> {
            String key = asset.getStorageKey();
            if (key != null && "LOCAL".equalsIgnoreCase(properties.getStorage().getProvider())) {
                key = key.replace('\\', '/').replaceAll("/(?:\\./)+", "/");
            }
            if (!ordinary(key)) return;
            unregistered.remove(key); // every status and even ambiguous provider metadata protect the object
            if ("AVAILABLE".equals(asset.getStatus()) && !objects.contains(key) && inScope(asset)) absent.add(key);
        });
        int missing = 0;
        for (String key : absent) if (storage.missingForReconciliation(key)) missing++;
        unregistered.removeAll(assetManager.registeredStorageKeys(unregistered));

        Map<String, Observation> current = new HashMap<>();
        for (var entry : proofs.entrySet()) {
            var upload = entry.getValue();
            if (unregistered.contains(entry.getKey())) {
                Instant modified = storage.currentGenerationTime(upload.image());
                if (modified != null && modified.isAfter(Instant.EPOCH)) {
                    current.put(entry.getKey(), new Observation(upload, modified));
                    continue;
                }
            }
            recorder.forget(upload);
        }
        Instant now = clock.instant();
        if (metrics != null) {
            metrics.reconciliation("UNREGISTERED", unregistered.size());
            metrics.reconciliation("MISSING", missing);
        }
        lastReport = new ImageStorageReconciliationReport(staging, unregistered.size(), missing);
        if (now.isBefore(lastScan)) return lastReport;
        if (!properties.getStorage().isReconciliationReportOnly()
            && !TransactionSynchronizationManager.isActualTransactionActive()) {
            for (var entry : current.entrySet()) {
                var observation = entry.getValue();
                if (observation.equals(previous.get(entry.getKey()))
                    && observation.modified().isBefore(now.minus(Duration.ofHours(24)))) {
                    removeIfUnreferenced(observation);
                }
            }
        }
        reported = Map.copyOf(current);
        lastScan = now;
        return lastReport;
    }

    private void removeIfUnreferenced(Observation observation) {
        var upload = observation.upload();
        try {
            if (storage.deleteGeneration(upload.image(), observation.modified(), () -> stillUnreferenced(upload))) {
                recorder.forget(upload);
            } else if (recorder.retains(upload)) {
                log.warn("Image unregistered object cleanup unconfirmed");
            }
        } catch (IOException | RuntimeException exception) {
            log.warn("Image unregistered object cleanup failed: type={}", exception.getClass().getSimpleName());
        }
    }

    private boolean stillUnreferenced(AbandonedUpload upload) {
        if (!recorder.retains(upload) || properties.getStorage().isReconciliationReportOnly()) return false;
        if (!assetManager.hasStorageReference(upload.image().storageKey(), upload.assetId())) return true;
        recorder.forget(upload);
        return false;
    }

    private static boolean ordinary(String key) {
        return key != null && key.startsWith("images/") && !key.startsWith("images/vision/");
    }

    private boolean inScope(ImageAssetDTO asset) {
        var config = properties.getStorage();
        if (asset.getStorageNodeId() != null && !asset.getStorageNodeId().isEmpty()
            && !asset.getStorageNodeId().equals(config.getWorkerNode())) return false;
        if ("LOCAL".equalsIgnoreCase(config.getProvider())) {
            return "LOCAL".equals(asset.getStorageProvider())
                && (asset.getStorageBucket() == null || asset.getStorageBucket().isEmpty());
        }
        return "MINIO".equalsIgnoreCase(config.getProvider()) && "MINIO".equals(asset.getStorageProvider())
            && asset.getStorageBucket() != null && !asset.getStorageBucket().isBlank()
            && Objects.equals(asset.getStorageBucket(), config.getMinio().getBucket());
    }

    public ImageStorageReconciliationReport lastReport() {
        return lastReport;
    }
}
