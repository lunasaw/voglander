package io.github.lunasaw.voglander.client.vision;

/** Platform adapter for one fixed, trusted node kind. */
public interface VisionNodeExecutor {
    String kind();
    VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input);

    /** Cooperative host checks for long-running nodes. Never part of the plugin input. */
    default VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input, Runnable checkActive) {
        return execute(context, input);
    }
}
