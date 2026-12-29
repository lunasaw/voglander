package io.github.lunasaw.voglander.service.vision.runtime;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

/** Sanitized runtime failure with a stable code and no provider details. */
public final class VisionRuntimeException extends RuntimeException {
    private final VisionStableErrorCode code;
    public VisionRuntimeException(VisionStableErrorCode code) { this(code, code == null ? null : code.name()); }
    public VisionRuntimeException(VisionStableErrorCode code, String message) {
        super(message == null ? String.valueOf(code) : message);
        this.code = code;
    }
    public VisionStableErrorCode code() { return code; }
}
