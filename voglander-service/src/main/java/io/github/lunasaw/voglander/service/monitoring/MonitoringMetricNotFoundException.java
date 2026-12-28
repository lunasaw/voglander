package io.github.lunasaw.voglander.service.monitoring;

public class MonitoringMetricNotFoundException extends RuntimeException {
    public MonitoringMetricNotFoundException(String metricKey) { super("指标不存在: " + metricKey); }
}
