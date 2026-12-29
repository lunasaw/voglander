package io.github.lunasaw.voglander.client.vision;

import java.time.Duration;
import java.util.Map;

/** Validates the controlled worker response and maps it to a platform node result. */
public interface PythonPluginExecutor {
    VisionNodeResult execute(VisionNodeExecutionContext context, PythonWorkerTransport.PluginPin plugin,
                             String imageAssetRef, ImageAccessGrant grant, Map<String, Object> params,
                             Duration timeout);

    default VisionNodeResult execute(VisionNodeExecutionContext context, PythonWorkerTransport.PluginPin plugin,
        String imageAssetRef, ImageAccessGrant grant, Map<String, Object> params, Duration timeout, Runnable checkActive) {
        return execute(context, plugin, imageAssetRef, grant, params, timeout);
    }

    /** Requests cancellation of the current frame. Implementations may complete it asynchronously. */
    default void cancel(String taskId, String frameId) { }
}
