package io.github.lunasaw.voglander.manager.monitoring;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import org.springframework.stereotype.Component;

/** Named sampler boundary retained for operational wiring and future multi-instance scheduling. */
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class MonitoringMetricSampler {
    private final MonitoringMetricService service;

    public MonitoringMetricSampler(MonitoringMetricService service) {
        this.service = service;
    }

    public void sampleNow() {
        service.sampleNow();
    }
}
