package io.github.lunasaw.voglander.common.enums.event;

/**
 * Internal normalized signal types for Device Perception Events V1.0.
 */
public enum DeviceSignalTypeEnum {
    TRIGGER,
    SNAPSHOT,
    ACTIVE,
    INACTIVE;

    public static DeviceSignalTypeEnum fromWire(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "TRIGGER" -> TRIGGER;
            case "SNAPSHOT" -> SNAPSHOT;
            case "ACTIVE" -> ACTIVE;
            case "INACTIVE" -> INACTIVE;
            default -> null;
        };
    }
}
