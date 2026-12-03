package io.github.lunasaw.voglander.service.live;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;

public record RecordRange(LocalDateTime start, LocalDateTime end) {
    public static RecordRange parse(String start, String end) {
        try {
            LocalDateTime from = LocalDateTime.parse(start);
            LocalDateTime to = LocalDateTime.parse(end);
            Duration duration = Duration.between(from, to);
            if (duration.isNegative() || duration.isZero() || duration.compareTo(Duration.ofDays(1)) > 0) {
                throw new IllegalArgumentException("结束时间须晚于开始时间，单次最长 24 小时");
            }
            return new RecordRange(from, to);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("无效的设备本地时间", e);
        }
    }
}
