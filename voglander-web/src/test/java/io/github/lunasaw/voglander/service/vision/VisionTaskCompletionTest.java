package io.github.lunasaw.voglander.service.vision;

import java.time.Instant;
import java.util.List;

import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONArray;
import io.github.lunasaw.voglander.client.domain.task.TaskCompletionContext;
import io.github.lunasaw.voglander.repository.vision.VisionEventStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VisionTaskCompletionTest {
    @Test void completionExtractsStableIndexesWithoutDroppingEvidence() {
        var event = JSONObject.of("eventId", "event1", "taskId", "task1", "executionId", "attempt1",
            "occurredAt", "2026-12-03T09:00:00Z", "clip", "0123456789abcdef0123456789abcdef.mp4");
        var data = JSONObject.of("observations", JSONArray.of(event), "results", JSONArray.of(),
            "summary", JSONObject.of("hits", 1));
        List<VisionEventStore.Row> rows = VisionTaskCompletion.rows(new TaskCompletionContext("task1", "attempt1", 1), data);
        assertEquals(Instant.parse("2026-12-03T09:00:00Z").toEpochMilli(), rows.get(0).occurredMs());
        assertEquals(event, JSONObject.parseObject(rows.get(0).eventJson()));
        assertThrows(IllegalArgumentException.class,
            () -> VisionTaskCompletion.rows(new TaskCompletionContext("another-task", "attempt1", 1), data));
    }
}
