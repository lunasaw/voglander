package io.github.lunasaw.voglander.common.enums.event;

/**
 * Normative diagnostic codes defined in Device Perception Events V1.0 §14 (exact 15 codes).
 */
public enum DeviceEventDiagnosticCode {
    LOSSLESS_INPUT_UNAVAILABLE,
    UNKNOWN_NAMESPACE,
    UNKNOWN_TOPIC,
    INVALID_PROPERTY_OPERATION,
    INVALID_BOOLEAN,
    MULTI_VALUE_PROPERTY,
    OVERSIZE,
    REGISTRATION_IDENTITY_UNAVAILABLE,
    STALE_SUBSCRIPTION,
    SOURCE_DRIFT,
    UNTRUSTED_DEVICE_TIME,
    UNORDERED_INPUT,
    DEDUP_FACT_CONFLICT,
    MULTIPLE_ACTIVE,
    UNMATCHED_RECOVERY
}
