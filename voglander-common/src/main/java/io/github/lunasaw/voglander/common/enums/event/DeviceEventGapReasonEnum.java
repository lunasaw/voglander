package io.github.lunasaw.voglander.common.enums.event;

/**
 * Allowed continuity gap reasons for ONVIF sources in {@code tb_event_source_state.gap_reason}.
 */
public enum DeviceEventGapReasonEnum {
    OFFLINE,
    DELETED,
    SUBSCRIPTION_LOST,
    OBSERVATION_GAP;

    public static DeviceEventGapReasonEnum fromWire(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "OFFLINE" -> OFFLINE;
            case "DELETED" -> DELETED;
            case "SUBSCRIPTION_LOST" -> SUBSCRIPTION_LOST;
            case "OBSERVATION_GAP" -> OBSERVATION_GAP;
            default -> null;
        };
    }
}
