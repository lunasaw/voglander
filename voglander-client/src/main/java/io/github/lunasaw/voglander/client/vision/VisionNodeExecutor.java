package io.github.lunasaw.voglander.client.vision;

/** Platform adapter for one fixed, trusted node kind. */
public interface VisionNodeExecutor {
    String kind();
    VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input);
}
