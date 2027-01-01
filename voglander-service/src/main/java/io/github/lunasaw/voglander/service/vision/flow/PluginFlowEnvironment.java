package io.github.lunasaw.voglander.service.vision.flow;

import java.util.List;

/** Deployment capabilities only. Registration is never proof of a trusted executor. */
public interface PluginFlowEnvironment {
    record Version(String pluginId, String version) {}
    boolean runtime();
    boolean python();
    enum Management { ENABLED, DISABLED, UNAVAILABLE }
    Management management();
    List<Version> registered();
}
