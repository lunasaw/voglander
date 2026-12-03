package io.github.lunasaw.voglander.service.vision;

import java.util.List;

import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.task.TaskCompletionContext;
import io.github.lunasaw.voglander.client.service.task.TaskCompletionParticipant;
import io.github.lunasaw.voglander.repository.vision.VisionEventStore;

/** Writes only task-owned facts through the existing completion transaction. */
final class VisionTaskCompletion implements TaskCompletionParticipant {
    private final VisionEventStore store;

    VisionTaskCompletion(VisionEventStore store) {
        this.store = store;
    }

    @Override public void complete(TaskCompletionContext context, JSONObject data) {
        var batch = JSONObject.of("summary", data.getJSONObject("summary"), "results", data.getJSONArray("results"));
        store.complete(context.taskId(), context.executionId(), batch.toJSONString(), rows(context, data));
    }

    static List<VisionEventStore.Row> rows(TaskCompletionContext context, JSONObject data) {
        return data.getJSONArray("observations").stream().map(value -> {
            var row = (JSONObject) value;
            if (!context.taskId().equals(row.getString("taskId"))
                || !context.executionId().equals(row.getString("executionId"))) {
                throw new IllegalArgumentException("Vision event does not belong to its claimed execution");
            }
            return new VisionEventStore.Row(row.getString("eventId"), row.getInstant("occurredAt").toEpochMilli(),
                row.toJSONString());
        }).toList();
    }
}
