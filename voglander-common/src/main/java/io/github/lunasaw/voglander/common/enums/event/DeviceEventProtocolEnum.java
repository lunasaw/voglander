package io.github.lunasaw.voglander.common.enums.event;

/**
 * Canonical protocol codes for Device Perception Events V1.0.
 */
public enum DeviceEventProtocolEnum {
    GB28181,
    ONVIF;

    public static DeviceEventProtocolEnum fromWire(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "GB28181" -> GB28181;
            case "ONVIF" -> ONVIF;
            default -> null;
        };
    }
}
