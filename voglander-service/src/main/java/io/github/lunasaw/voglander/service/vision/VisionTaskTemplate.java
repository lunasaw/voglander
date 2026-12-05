package io.github.lunasaw.voglander.service.vision;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import io.github.lunasaw.voglander.common.enums.task.TaskModeEnum;

/** Defines the request contract independently of execution, video, and timeline storage. */
public enum VisionTaskTemplate {
    SINGLE_LIVE(TaskModeEnum.ONCE),
    CONTINUOUS_LIVE(TaskModeEnum.FIXED_RATE),
    ARCHIVE(TaskModeEnum.ONCE);

    public static final int PAYLOAD_VERSION = 1;
    public static final long DEFAULT_PERIOD_SECONDS = 5;
    public static final long MIN_PERIOD_SECONDS = 5;
    public static final long MAX_PERIOD_SECONDS = 300;
    public static final Duration MAX_ARCHIVE_WINDOW = Duration.ofHours(1);

    private static final Set<String> FIXTURE_ROSTER = Set.of("amber", "navy");
    private final TaskModeEnum runMode;

    VisionTaskTemplate(TaskModeEnum runMode) {
        this.runMode = runMode;
    }

    public Plan plan(String detector, String subject, Long seconds, Instant begin, Instant end, Instant now) {
        final Detector kind;
        try {
            kind = Detector.valueOf(detector == null ? "" : detector);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("检测类型无效");
        }
        if (kind == Detector.SYNTHETIC_FACE && (subject == null || !FIXTURE_ROSTER.contains(subject))) {
            throw new IllegalArgumentException("仅支持预登记的合成演练角色");
        }
        if (kind == Detector.PERSON && subject != null) {
            throw new IllegalArgumentException("人形检测不接受身份目标");
        }
        if (now == null) {
            throw new IllegalArgumentException("未提供任务时间基准");
        }

        Long cadence = null;
        if (this == CONTINUOUS_LIVE) {
            cadence = seconds == null ? DEFAULT_PERIOD_SECONDS : seconds;
            if (cadence < MIN_PERIOD_SECONDS || cadence > MAX_PERIOD_SECONDS) {
                throw new IllegalArgumentException("持续采样间隔须为 5–300 秒");
            }
        } else if (seconds != null) {
            throw new IllegalArgumentException("该模板不接受周期参数");
        }

        if (this == ARCHIVE) {
            if (begin == null || end == null || !begin.isBefore(end) || end.isAfter(now)
                || Duration.between(begin, end).compareTo(MAX_ARCHIVE_WINDOW) > 0) {
                throw new IllegalArgumentException("请选择有效历史时段，单次最长一小时");
            }
        } else if (begin != null || end != null) {
            throw new IllegalArgumentException("在线模板不接受历史时间段");
        }
        return new Plan(this, runMode, kind, subject, cadence, begin, end);
    }

    public enum Detector {
        PERSON,
        SYNTHETIC_FACE
    }

    public record Plan(VisionTaskTemplate template, TaskModeEnum runMode, Detector detector, String subject,
        Long periodSeconds, Instant begin, Instant end, String onvifDeviceId) {
        public Plan(VisionTaskTemplate template, TaskModeEnum runMode, Detector detector, String subject,
            Long periodSeconds, Instant begin, Instant end) {
            this(template, runMode, detector, subject, periodSeconds, begin, end, null);
        }
    }
}
