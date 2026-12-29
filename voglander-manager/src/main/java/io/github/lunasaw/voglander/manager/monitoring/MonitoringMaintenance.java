package io.github.lunasaw.voglander.manager.monitoring;

/** Snapshot maintenance callbacks used by the scheduler without depending on the service module. */
public interface MonitoringMaintenance {
    void sample();

    void cleanup();
}
