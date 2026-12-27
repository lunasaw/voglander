package io.github.lunasaw.voglander.common.enums.event;

/**
 * Event lifecycle mode for Device Perception Events V1.0.
 */
public enum DeviceEventModeEnum {
    INSTANT,
    DURATION;

    public static DeviceEventModeEnum fromWire(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "INSTANT" -> INSTANT;
            case "DURATION" -> DURATION;
            default -> null;
        };
    }
}
