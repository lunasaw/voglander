package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager.Change;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager.Identity;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager.Summary;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTaskLabelMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTaskLabelMapper.Row;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTaskLabelManager {
    private final VisionTaskLabelMapper labels;
    private final VisionPipelineEventReadManager events;

    public record Query(int page, int size, String taskId, String releaseId, String groupName, String tag) { }
    public record Labels(String taskId, String groupName, List<String> tags, int labelVersion) {
        public Labels {
            tags = List.copyOf(tags);
        }
    }
    public record Item(Summary task, Labels labels, boolean canEditLabels) { }
    public record Page(List<Item> items, long total) { }

    public Page page(String site, long actor, boolean permitted, Query query) {
        String owner = Long.toString(actor);
        int use = permitted ? 1 : 0;
        var filter = new VisionTaskLabelMapper.Filter(query.taskId(), query.releaseId(), query.groupName(), query.tag());
        long total = labels.count(actor, owner, use, filter);
        long offset = (query.page() - 1L) * query.size();
        if (total <= offset) return new Page(List.of(), total);
        var rows = labels.page(actor, owner, use, filter, offset, query.size());
        var tasks = rows.stream().collect(Collectors.groupingBy(Row::taskId, LinkedHashMap::new, Collectors.toList()));
        var reviewable = tasks.values().stream().map(group -> group.get(0))
            .filter(Row::canReview).map(Row::taskId).toList();
        var latest = events.latest(site, reviewable);
        var items = new ArrayList<Item>(tasks.size());
        for (var group : tasks.values()) {
            var row = group.get(0);
            boolean edit = permitted && row.canUse() && (actor == 1 || owner.equals(row.ownerId()));
            var tags = group.stream().map(Row::tag).filter(Objects::nonNull).toList();
            var metadata = new Labels(row.taskId(), row.groupName(), tags, row.labelVersion());
            items.add(new Item(summary(row, edit, latest.get(row.taskId())), metadata, edit));
        }
        return new Page(items, total);
    }

    private static Summary summary(Row row, boolean edit, Change latest) {
        var task = new Identity(row.taskId(), row.ownerId(), row.releaseId(), row.deviceId(), row.channelId(), 0);
        boolean control = edit && ("RUNNING".equals(row.state()) || "PAUSED".equals(row.state()));
        return new Summary(task, Objects.requireNonNullElse(row.deviceName(), row.deviceId()),
            Objects.requireNonNullElse(row.channelName(), row.channelId()), row.state(), row.executionState(),
            row.health(), control, row.canReview(),
            row.observedAt() == null ? null : row.observedAt().toInstant(ZoneOffset.UTC).toEpochMilli(),
            row.presence() == null ? null : Boolean.valueOf(row.presence()), latest,
            row.templateId(), VisionTemplateManager.templateName(row.graphJson()), row.revision());
    }

    /** The caller has locked and checked the live task binding. Clearing also advances its label version. */
    @Transactional(rollbackFor = Exception.class)
    public boolean replace(String taskId, int expectedVersion, String groupName, List<String> tags) {
        int changed = expectedVersion == 0 ? labels.insertFirst(taskId, groupName)
            : labels.replaceGroup(taskId, expectedVersion, groupName);
        if (changed == 0) return false;
        if (changed != 1) throw new IllegalStateException("Unexpected label update count");
        labels.deleteTags(taskId);
        if (!tags.isEmpty() && labels.insertTags(taskId, tags) != tags.size()) {
            throw new IllegalStateException("Incomplete task tag replacement");
        }
        return true;
    }
}
