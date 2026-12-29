package io.github.lunasaw.voglander.client.vision;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import java.util.Map;

/** Immutable node output. A failed result has no business output and cannot be treated as a negative detection. */
public final class VisionNodeResult {
    private final boolean success;
    private final Map<String, Object> output;
    private final VisionStableErrorCode errorCode;
    private final String diagnostic;

    private VisionNodeResult(boolean success, Map<String, Object> output, VisionStableErrorCode errorCode,
        String diagnostic) {
        this.success = success;
        this.output = output == null ? Map.of() : Map.copyOf(output);
        this.errorCode = errorCode;
        this.diagnostic = diagnostic;
    }

    public static VisionNodeResult success(Map<String, ?> output) {
        return new VisionNodeResult(true, output == null ? Map.of() : Map.copyOf(output), null, null);
    }
    public static VisionNodeResult failure(VisionStableErrorCode code, String diagnostic) {
        if (code == null) throw new IllegalArgumentException("error code required");
        return new VisionNodeResult(false, Map.of(), code, diagnostic == null ? code.name() : diagnostic);
    }
    public boolean success() { return success; }
    public boolean isSuccess() { return success; }
    public Map<String, Object> output() { return output; }
    public VisionStableErrorCode errorCode() { return errorCode; }
    public String diagnostic() { return diagnostic; }
    public Object value(String key) { return output.get(key); }
}
