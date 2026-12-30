package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateTaskMapper;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateManager {
    private final VisionTemplateMapper templates;
    private final VisionTemplateTaskMapper tasks;
    private final BizTaskManager businessTasks;

    public record Grant(long userId, String deviceId, String channelId, boolean canUse, boolean canReview) { }
    public record Rights(boolean canUse, boolean canReview) { }
    public record Camera(String deviceId, String channelId, String deviceName, String channelName, boolean online) { }

    public record CatalogEntry(String templateId, String releaseId, String templateName, int revision,
                               boolean current, boolean canUse, boolean canReview, String graphJson) { }

    public List<CatalogEntry> catalog(long actor) {
        return templates.catalog(actor).stream().map(row -> new CatalogEntry(row.templateId(), row.releaseId(),
            templateName(row.graphJson()), row.revision(), row.current(), row.canUse(), row.canReview(), row.graphJson()))
            .toList();
    }

    static String templateName(String graphJson) {
        return JSON.parseObject(graphJson).getString("displayName");
    }

    public boolean managed(String templateId) {
        return templates.managed(templateId);
    }

    public boolean released(String release) {
        return templates.version(release) != null;
    }

    public boolean selectable(String release) {
        var version = templates.version(release);
        return version != null && version.current();
    }

    public boolean lockForPublication() {
        templates.lockPublisher();
        return lock();
    }

    public boolean lock() {
        templates.reserveWriter();
        return templates.lockTemplate() != null;
    }

    public boolean enabled(long actor) {
        return actor > 0 && templates.enabled(actor) == 1;
    }

    public String published() {
        return templates.published();
    }

    public Rights rights(long actor, String release) {
        var rights = templates.rights(actor, release);
        return new Rights(rights.canUse() == 1, rights.canReview() == 1);
    }

    public String useGrant(long actor, String release, String device, String channel) {
        return templates.useGrant(actor, release, device, channel);
    }

    public boolean canReview(long actor, String task) {
        return tasks.canReview(actor, task) == 1;
    }

    public List<Grant> grants(String release) {
        return templates.grants(release).stream()
            .map(row -> new Grant(row.userId(), row.deviceId(), row.channelId(), row.canUse(), row.canReview())).toList();
    }

    @Transactional
    public void replace(long administrator, String release, Grant grant) {
        var row = new VisionTemplateMapper.Assignment(grant.userId(), grant.deviceId(), grant.channelId(),
            grant.canUse(), grant.canReview());
        // Keep continuous use stable across review-only edits. A restored use always gets a fresh identity.
        String current = grant.canUse()
            ? templates.assignedUseGrant(grant.userId(), release, grant.deviceId(), grant.channelId()) : null;
        if (!grant.canUse() && templates.removeUse(release, row) == 1) {
            if (grant.userId() != 1) cancelRevokedTask(administrator, release, grant);
        } else {
            templates.remove(release, row);
        }
        if (!grant.canUse() && !grant.canReview()) return;
        String grantId = current == null ? UUID.randomUUID().toString() : current;
        if (templates.add(release, row, grantId, grant.canUse() ? 1 : 0, grant.canReview() ? 1 : 0) != 1) {
            throw new IllegalStateException("Assignment not persisted");
        }
    }

    private void cancelRevokedTask(long administrator, String release, Grant grant) {
        var active = tasks.active(release, grant.deviceId(), grant.channelId());
        String owner = Long.toString(grant.userId());
        if (active == null || !owner.equals(active.ownerId())) return;
        tasks.revoke(release, grant.deviceId(), grant.channelId(), owner);
        var command = new BizTaskCommandDTO();
        command.setTaskId(active.taskId());
        command.setExpectedVersion(active.version());
        command.setCommand("CANCEL");
        command.setActorType("USER");
        command.setActorId(Long.toString(administrator));
        businessTasks.cancel(command);
        // Drain unclaimed work now. A running execution stays CANCELLING until worker or lease recovery.
        businessTasks.reconcileCancellation(active.taskId());
    }

    public Camera camera(String device, String channel) {
        var row = templates.camera(device, channel);
        return row != null && device.equals(row.deviceId()) && channel.equals(row.channelId()) ? camera(row) : null;
    }

    public List<Camera> cameras(long actor, String release) {
        return templates.cameras(actor, release).stream().map(VisionTemplateManager::camera).toList();
    }

    private static Camera camera(VisionTemplateMapper.Camera row) {
        return new Camera(row.deviceId(), row.channelId(), Objects.requireNonNullElse(row.deviceName(), row.deviceId()),
            Objects.requireNonNullElse(row.channelName(), row.channelId()), row.online());
    }
}
