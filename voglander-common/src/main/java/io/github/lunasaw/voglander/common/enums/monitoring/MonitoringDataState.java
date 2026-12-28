package io.github.lunasaw.voglander.common.enums.monitoring;

/** State of a sampled monitoring value. */
public enum MonitoringDataState {
    FRESH,
    PARTIAL,
    STALE,
    UNKNOWN,
    UNAVAILABLE
}
