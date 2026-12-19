package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class BusinessTaskMetricsContractTest {

    @Test
    void queueGaugeTracksBothDirectionsWithoutReRegistration() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new BusinessTaskMetrics(registry);
            for (int depth : new int[]{0, 7, 2, 0, -1}) {
                metrics.recordQueueDepth(depth);
                var gauge = registry.get("voglander.business.queue.depth").gauge();
                assertEquals(Math.max(0, depth), gauge.value());
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void uppercaseIdentifiersCannotCreateUnboundedSeries() {
        var registry = new SimpleMeterRegistry();
        var metrics = new BusinessTaskMetrics(registry);
        for (int i = 0; i < 100; i++) {
            metrics.recordTask("CUSTOM_" + i, "USER_" + i);
            metrics.recordRetry("IMAGE_COLLECTION", "MESSAGE_" + i);
        }
        assertEquals(2, registry.getMeters().size());
        assertEquals(100, registry.get("voglander.business.task.count").tags("task_type", "unknown", "state", "unknown")
            .counter().count());
        assertEquals(100, registry.get("voglander.business.retry.count").tags("task_type", "IMAGE_COLLECTION",
            "result", "unknown").counter().count());
        registry.close();
    }

    @Test
    void metricsUseBoundedTagsAndCollapseBusinessIdentifiers() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        BusinessTaskMetrics metrics = new BusinessTaskMetrics(registry);

        metrics.recordTask("btask_123", "RUNNING");
        metrics.recordExecution("IMAGE_COLLECTION", "RUNNING");
        metrics.recordExecutionDuration("IMAGE_COLLECTION", Duration.ofMillis(12));
        metrics.recordSchedulerLag("IMAGE_COLLECTION", Duration.ofMillis(3));
        metrics.recordRetry("IMAGE_COLLECTION", "TIMEOUT");
        metrics.recordLeaseRecovery("IMAGE_COLLECTION", "RETRY_WAIT");
        metrics.recordProgressWrite("IMAGE_COLLECTION", false);

        for (Meter meter : registry.getMeters()) {
            meter.getId().getTags().forEach(tag -> {
                assertFalse(BusinessTaskMetrics.forbiddenTagKeys().contains(tag.getKey()));
                assertFalse(tag.getValue().contains("btask_123"));
            });
        }
        assertTrue(registry.get("voglander.business.task.count").counter().count() > 0);
    }
}
