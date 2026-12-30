package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager.Change;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateTaskMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateTaskManager {
    private final VisionTemplateTaskMapper tasks;
    private final VisionPipelineEventReadManager events;

    public record Identity(String taskId, String owner, String release, String device, String channel, int version) { }
    public record Summary(Identity identity, String deviceName, String channelName, String state, String executionState,
                          String health, boolean canControl, boolean canReview, Long observedTime,
                          Boolean hasPerson, Change latestEvent, String templateId, String templateName, int revision) { }
    public record Page(List<Summary> items, long total) { }

    public Identity task(String taskId) {
        return identity(tasks.byId(taskId));
    }

    public Identity active(String release, String device, String channel) {
        return identity(tasks.active(release, device, channel));
    }

    public Identity replay(long actor, String digest) {
        return identity(tasks.replay(actor, digest));
    }

    public void remember(long actor, String digest, String taskId) {
        if (tasks.remember(actor, digest, taskId) != 1) throw new IllegalStateException("Task reference not saved");
    }

    public Page page(String site, long actor, boolean permitted, int page, int size) {
        String owner = Long.toString(actor);
        int use = permitted ? 1 : 0;
        long total = tasks.count(actor, owner, use);
        long offset = (page - 1L) * size;
        if (total <= offset) return new Page(List.of(), total);
        var rows = tasks.page(actor, owner, use, offset, size);
        var latest = events.latest(site, rows.stream().filter(VisionTemplateTaskMapper.Summary::canReview)
            .map(VisionTemplateTaskMapper.Summary::taskId).toList());
        var items = rows.stream().map(row -> {
            var binding = new Identity(row.taskId(), row.ownerId(), row.releaseId(), row.deviceId(), row.channelId(), 0);
            boolean control = permitted && row.canUse() && (actor == 1 || owner.equals(row.ownerId()))
                && ("RUNNING".equals(row.state()) || "PAUSED".equals(row.state()));
            return new Summary(binding, Objects.requireNonNullElse(row.deviceName(), row.deviceId()),
                Objects.requireNonNullElse(row.channelName(), row.channelId()), row.state(), row.executionState(),
                row.health(), control, row.canReview(),
                row.observedAt() == null ? null : row.observedAt().toInstant(ZoneOffset.UTC).toEpochMilli(),
                row.presence() == null ? null : Boolean.valueOf(row.presence()), latest.get(row.taskId()),
                row.templateId(), VisionTemplateManager.templateName(row.graphJson()), row.revision());
        }).toList();
        return new Page(items, total);
    }

    private static Identity identity(VisionTemplateTaskMapper.Identity row) {
        return row == null ? null : new Identity(row.taskId(), row.ownerId(), row.releaseId(),
            row.deviceId(), row.channelId(), row.version());
    }
}
