package io.github.lunasaw.voglander.client.domain.vision;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum;

import java.util.Map;

/** Result returned by a node adapter. Failed results never masquerade as an absent person. */
public record VisionNodeResult(boolean success, Map<String, Object> output,
                               VisionStableErrorCodeEnum errorCode, String errorMessage) {
    public VisionNodeResult {
        output = output == null ? Map.of() : Map.copyOf(output);
        errorCode = errorCode == null ? VisionStableErrorCodeEnum.NONE : errorCode;
        if (success && errorCode != VisionStableErrorCodeEnum.NONE) {
            throw new IllegalArgumentException("successful node result cannot contain an error code");
        }
        if (!success && errorCode == VisionStableErrorCodeEnum.NONE) {
            throw new IllegalArgumentException("failed node result must contain an error code");
        }
    }

    public static VisionNodeResult success(Map<String, Object> output) {
        return new VisionNodeResult(true, output, VisionStableErrorCodeEnum.NONE, null);
    }

    public static VisionNodeResult failure(VisionStableErrorCodeEnum code, String message) {
        return new VisionNodeResult(false, Map.of(), code, message);
    }
}
