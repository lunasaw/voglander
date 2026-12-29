package io.github.lunasaw.voglander.service.vision.orchestration;

/** A deterministic validation failure. The code is safe to expose in an API response. */
public final class OrchestrationValidationException extends IllegalArgumentException {
    private final OrchestrationErrorCode code;

    public OrchestrationValidationException(OrchestrationErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public OrchestrationErrorCode code() {
        return code;
    }
}
