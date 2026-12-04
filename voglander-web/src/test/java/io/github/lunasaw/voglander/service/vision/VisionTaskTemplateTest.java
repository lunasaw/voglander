package io.github.lunasaw.voglander.service.vision;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import io.github.lunasaw.voglander.common.enums.task.TaskModeEnum;

class VisionTaskTemplateTest {
    private static final Instant NOW = Instant.parse("2026-12-03T13:00:00Z");

    @Test
    void singleScanDoesNotRequireOrInheritMonitorCadence() {
        var plan = VisionTaskTemplate.SINGLE_LIVE.plan("SYNTHETIC_FACE", "amber", null, null, null, NOW);
        assertEquals(TaskModeEnum.ONCE, plan.runMode());
        assertNull(plan.periodSeconds());
        assertThrows(IllegalArgumentException.class,
            () -> VisionTaskTemplate.SINGLE_LIVE.plan("SYNTHETIC_FACE", "amber", 5L, null, null, NOW));
    }

    @Test
    void recurringPersonDetectionUsesTheCadenceWithoutAnyFaceSubject() {
        var plan = VisionTaskTemplate.CONTINUOUS_LIVE.plan("PERSON", null, null, null, null, NOW);
        assertEquals(TaskModeEnum.FIXED_RATE, plan.runMode());
        assertEquals(5L, plan.periodSeconds());
        assertThrows(IllegalArgumentException.class,
            () -> VisionTaskTemplate.CONTINUOUS_LIVE.plan("PERSON", null, 1L, null, null, NOW));
    }

    @Test
    void archiveBoundsAreHistoricalAndOrdered() {
        var start = NOW.minusSeconds(900);
        var end = NOW.minusSeconds(60);
        var plan = VisionTaskTemplate.ARCHIVE.plan("SYNTHETIC_FACE", "navy", null, start, end, NOW);
        assertEquals(TaskModeEnum.ONCE, plan.runMode());
        assertEquals(start, plan.begin());
        assertEquals(end, plan.end());
        assertThrows(IllegalArgumentException.class,
            () -> VisionTaskTemplate.ARCHIVE.plan("SYNTHETIC_FACE", "navy", null, start,
                NOW.plusSeconds(1), NOW));
        assertThrows(IllegalArgumentException.class,
            () -> VisionTaskTemplate.ARCHIVE.plan("SYNTHETIC_FACE", "navy", null, end, start, NOW));
    }

    @Test
    void faceSelectionCannotEscapeTheBuiltInRoster() {
        assertThrows(IllegalArgumentException.class,
            () -> VisionTaskTemplate.SINGLE_LIVE.plan("SYNTHETIC_FACE", "https://example.org/a.jpg",
                null, null, null, NOW));
        assertThrows(IllegalArgumentException.class,
            () -> VisionTaskTemplate.SINGLE_LIVE.plan("FACE", "amber", null, null, null, NOW));
    }
}
