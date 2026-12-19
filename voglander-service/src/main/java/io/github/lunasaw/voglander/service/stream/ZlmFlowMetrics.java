package io.github.lunasaw.voglander.service.stream;

import java.util.Locale;

import io.github.lunasaw.voglander.common.event.ZlmFlowReport;
import io.github.lunasaw.voglander.common.event.ZlmFlowReport.Rejection;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Process-local observations. Retransmissions count as separate reports. */
@Component
@ConditionalOnProperty(name = "voglander.zlm.flow-report.enabled", havingValue = "true")
@EnableConfigurationProperties(ZlmFlowProperties.class)
@RequiredArgsConstructor
public class ZlmFlowMetrics {
    private final ZlmFlowProperties properties;
    private final MediaNodeManager nodes;
    private final MeterRegistry registry;

    @EventListener
    public void record(ZlmFlowReport report) {
        if (report.rejection() != null) {
            reject(report.rejection());
            return;
        }
        String serverId = properties.serverIdFor(report.alias());
        if (serverId == null) {
            reject(Rejection.UNKNOWN_NODE);
            return;
        }
        boolean registered;
        try {
            registered = isRegistered(serverId);
        } catch (RuntimeException failure) {
            reject(Rejection.LOOKUP_FAILED);
            return;
        }
        if (!registered) {
            reject(Rejection.NODE_UNAVAILABLE);
            return;
        }
        var tags = Tags.of("media_node", report.alias(), "direction", report.player() ? "down" : "up");
        // Resolve all three meters before updating any, even if registration fails.
        var reports = registry.counter("zlm.flow.reports", tags);
        var bytes = registry.counter("zlm.flow.bytes", tags);
        var seconds = registry.counter("zlm.flow.seconds", tags);
        reports.increment();
        bytes.increment(report.totalBytes());
        seconds.increment(report.durationSeconds());
    }

    private boolean isRegistered(String serverId) {
        var node = nodes.getDTOByServerId(serverId);
        return node != null && node.getId() != null && serverId.equals(node.getServerId())
            && Boolean.TRUE.equals(node.getEnabled()) && Boolean.TRUE.equals(node.getHookEnabled());
    }

    private void reject(Rejection reason) {
        registry.counter("zlm.flow.rejected", "reason", reason.name().toLowerCase(Locale.ROOT)).increment();
    }
}
