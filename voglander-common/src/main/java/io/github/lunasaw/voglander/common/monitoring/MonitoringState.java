package io.github.lunasaw.voglander.common.monitoring;

/** Freshness state shared by monitoring snapshots and API responses. */
public enum MonitoringState {
    FRESH,
    PARTIAL,
    STALE,
    UNKNOWN,
    UNAVAILABLE
}
