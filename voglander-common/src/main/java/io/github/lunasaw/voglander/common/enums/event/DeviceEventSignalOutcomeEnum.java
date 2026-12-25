package io.github.lunasaw.voglander.common.enums.event;

/**
 * Terminal outcomes recorded in {@code tb_event_signal.outcome}.
 */
public enum DeviceEventSignalOutcomeEnum {
    CREATED,
    UPDATED,
    OBSERVED,
    BASELINE;

    public static DeviceEventSignalOutcomeEnum fromWire(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "CREATED" -> CREATED;
            case "UPDATED" -> UPDATED;
            case "OBSERVED" -> OBSERVED;
            case "BASELINE" -> BASELINE;
            default -> null;
        };
    }
}
