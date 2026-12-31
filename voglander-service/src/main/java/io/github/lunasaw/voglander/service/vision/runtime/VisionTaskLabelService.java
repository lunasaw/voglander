package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.List;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTaskLabelManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Labels are shared by everyone who can see the task, independent of the execution state. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTaskLabelService {
    private final VisionTemplateService access;
    private final VisionTemplateManager templates;
    private final VisionTemplateTaskManager tasks;
    private final VisionTaskLabelManager labels;

    @Transactional(readOnly = true)
    public VisionTaskLabelManager.Page page(long actor, VisionTaskLabelManager.Query query) {
        access.requireEnabled(actor);
        return labels.page(VisionReleaseService.SITE, actor, access.hasCapturePermissions(actor), query);
    }

    @Transactional(rollbackFor = Exception.class)
    public VisionTaskLabelManager.Labels replace(long actor, String taskId, int expectedVersion, String groupName,
                                                 List<String> tags) {
        if (!templates.lock()) throw VisionTemplateService.denied();
        var task = tasks.task(taskId);
        if (task == null || !task.taskId().equals(taskId)) throw VisionTemplateService.denied();
        if (actor == 1) {
            access.requireEnabled(actor);
            if (!templates.released(task.release())) throw VisionTemplateService.denied();
        } else {
            if (!Long.toString(actor).equals(task.owner())) throw VisionTemplateService.denied();
            access.requireUse(actor, task.release(), task.device(), task.channel());
        }
        if (!labels.replace(taskId, expectedVersion, groupName, tags)) throw VisionTemplateService.conflict();
        return new VisionTaskLabelManager.Labels(taskId, groupName, tags, expectedVersion + 1);
    }
}
