package io.github.lunasaw.voglander.service.image;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import io.github.lunasaw.voglander.client.domain.image.StoredImage;

import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/** Small, bounded signal for provider objects that could not be compensated. */
@Component
@Slf4j
public class ImageOrphanRecorder {
    record AbandonedUpload(StoredImage image, String assetId) {}

    private final Map<String, AbandonedUpload> abandoned = new LinkedHashMap<>();
    private final AtomicLong count = new AtomicLong();
    private final ImageDomainMetrics metrics;

    public ImageOrphanRecorder() {
        this(null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ImageOrphanRecorder(ImageDomainMetrics metrics) {
        this.metrics = metrics;
    }

    public void record(String kind, String storageKey) {
        count.incrementAndGet();
        if (metrics != null) metrics.orphan(kind);
        log.error("Image storage orphan recorded: kind={}, storageKeyPresent={}", ImageLogSanitizer.code(kind),
            storageKey != null && !storageKey.trim().isEmpty());
    }

    // Proof is deliberately local and bounded. Losing it leaves the object report-only.
    synchronized void abandonedUpload(StoredImage image, String assetId) {
        abandoned.put(image.storageKey(), new AbandonedUpload(image, assetId));
        if (abandoned.size() > 1024) abandoned.remove(abandoned.keySet().iterator().next());
    }

    synchronized Map<String, AbandonedUpload> abandonedUploads() {
        return Map.copyOf(abandoned);
    }

    synchronized boolean retains(AbandonedUpload upload) {
        return abandoned.get(upload.image().storageKey()) == upload;
    }

    synchronized void forget(AbandonedUpload upload) {
        abandoned.remove(upload.image().storageKey(), upload);
    }

    public long count() {
        return count.get();
    }
}
