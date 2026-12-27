package io.github.lunasaw.voglander.common.enums.event;

/**
 * Event status values for Device Perception Events V1.0.
 */
public enum DeviceEventStatusEnum {
    OCCURRED,
    ACTIVE,
    ENDED,
    UNKNOWN;

    public static DeviceEventStatusEnum fromWire(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "OCCURRED" -> OCCURRED;
            case "ACTIVE" -> ACTIVE;
            case "ENDED" -> ENDED;
            case "UNKNOWN" -> UNKNOWN;
            default -> null;
        };
    }
}
