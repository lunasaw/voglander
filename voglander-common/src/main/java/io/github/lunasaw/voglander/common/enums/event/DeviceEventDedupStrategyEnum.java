package io.github.lunasaw.voglander.common.enums.event;

/**
 * Immutable per-source deduplication strategies locked in {@code tb_event_source_state.dedup_strategy}.
 */
public enum DeviceEventDedupStrategyEnum {
    GB1("gb1"),
    ID1("id1"),
    ON1_SEQ("on1-seq"),
    ON1_TIME("on1-time");

    private final String wireValue;

    DeviceEventDedupStrategyEnum(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public boolean isAllowedFor(DeviceEventProtocolEnum protocol) {
        if (protocol == null) {
            return false;
        }
        return switch (protocol) {
            case GB28181 -> this == GB1 || this == ID1;
            case ONVIF -> this == ID1 || this == ON1_SEQ || this == ON1_TIME;
        };
    }

    public static DeviceEventDedupStrategyEnum fromWire(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "gb1" -> GB1;
            case "id1" -> ID1;
            case "on1-seq" -> ON1_SEQ;
            case "on1-time" -> ON1_TIME;
            default -> null;
        };
    }
}
