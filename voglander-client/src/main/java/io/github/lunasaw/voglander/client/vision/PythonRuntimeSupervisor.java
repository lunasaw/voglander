package io.github.lunasaw.voglander.client.vision;

/** Lifecycle boundary for a local, controlled, long-lived Python worker. */
public interface PythonRuntimeSupervisor extends AutoCloseable {
    void start(PythonWorkerTransport.PluginPin plugin);
    boolean isReady(PythonWorkerTransport.PluginPin plugin);
    void stop(PythonWorkerTransport.PluginPin plugin);
    @Override default void close() { }
}
