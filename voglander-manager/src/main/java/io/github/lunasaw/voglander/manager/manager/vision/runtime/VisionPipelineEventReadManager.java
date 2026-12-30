package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineEventReadMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineEventReadMapper.Row;
import lombok.RequiredArgsConstructor;

/** Keeps the original event visible even when its evidence has expired or is no longer bound. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionPipelineEventReadManager {
    private final VisionPipelineEventReadMapper events;

    public enum Status { READY, PENDING, EXPIRED, UNAVAILABLE }
    public record Change(String taskId, String eventId, Instant observedAt, boolean before, boolean after,
                         Status status, String assetId, long attempt) {}
    public record Window(List<Change> items, long total) {}

    @Transactional(readOnly = true)
    public Window page(String site, String taskId, long offset, int limit) {
        long count = events.count(site, taskId);
        if (offset >= count) return new Window(List.of(), count);
        var now = LocalDateTime.now();
        return new Window(events.changes(site, taskId, null, offset, limit).stream()
            .map(row -> toChange(taskId, row, now)).toList(), count);
    }

    Map<String, Change> latest(String site, List<String> taskIds) {
        if (taskIds.isEmpty()) return Map.of();
        var result = new HashMap<String, Change>();
        var now = LocalDateTime.now();
        for (Row row : events.latest(site, taskIds)) {
            if (result.put(row.taskId(), toChange(row.taskId(), row, now)) != null) {
                throw new IllegalStateException("Ambiguous pipeline change");
            }
        }
        return result;
    }

    public Change find(String site, String taskId, String eventId) {
        var matches = events.changes(site, taskId, eventId, 0, 2);
        if (matches.size() != 1 || !eventId.equals(matches.get(0).eventId())) return null;
        return toChange(taskId, matches.get(0), LocalDateTime.now());
    }

    private static Change toChange(String taskId, Row row, LocalDateTime now) {
        if (!taskId.equals(row.taskId()) || !VisionPipelineState.sha256(row.payload()).equals(row.digest())) {
            throw new IllegalStateException("Invalid pipeline event");
        }
        var payload = JSON.parseObject(row.payload());
        var change = payload.getJSONObject("transition");
        if (!"voglander.person.presence.changed.v1".equals(payload.get("eventType"))
            || !taskId.equals(payload.get("taskId")) || !row.transitionKey().equals(payload.get("transitionKey"))
            || change == null || !(change.get("from") instanceof Boolean before)
            || !(change.get("to") instanceof Boolean after) || before.equals(after)) {
            throw new IllegalStateException("Invalid presence change");
        }
        String asset = row.requestAsset();
        var evidence = payload.getJSONObject("evidence");
        if (asset == null || row.assetStatus() == null || !asset.equals(payload.get("imageAssetRef"))
            || evidence == null || !asset.equals(evidence.get("imageAssetRef"))) {
            asset = null;
        }
        return new Change(taskId, row.eventId(), Instant.parse(payload.getString("observedAt")), before, after,
            asset == null ? Status.UNAVAILABLE : status(row, now), asset, row.attempt());
    }

    private static Status status(Row row, LocalDateTime now) {
        if ("DELETED".equals(row.assetStatus()) || (row.expiresAt() != null && !row.expiresAt().isAfter(now))) {
            return Status.EXPIRED;
        }
        if (!"AVAILABLE".equals(row.assetStatus())) return Status.UNAVAILABLE;
        if ("PENDING".equals(row.requestStatus()) || "PROCESSING".equals(row.requestStatus())) return Status.PENDING;
        return "SUCCEEDED".equals(row.requestStatus()) && "EVENT_EVIDENCE".equals(row.policy())
            ? Status.READY : Status.UNAVAILABLE;
    }
}
