package io.github.lunasaw.voglander.service.vision.runtime;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager;
import io.github.lunasaw.voglander.service.idempotency.IdempotencyKeyValidator;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateTaskService {
    private final VisionTemplateService access;
    private final VisionTemplateManager templates;
    private final VisionTemplateTaskManager records;
    private final VisionPipelineTaskService pipelines;
    private final BizTaskManager tasks;

    public enum Action { PAUSE, RESUME, STOP }

    @Transactional
    public String start(long actor, String release, String device, String channel, String key) {
        String digest = CanonicalJsonHasher.sha256(IdempotencyKeyValidator.validateRequired(key));
        // Lock before selecting a replay or active winner, including when no task exists yet.
        if (!templates.lock()) throw VisionTemplateService.denied();
        access.requireUse(actor, release, device, channel);
        String owner = Long.toString(actor);
        var replay = records.replay(actor, digest);
        if (replay != null) {
            if ((actor != 1 && !owner.equals(replay.owner())) || !release.equals(replay.release())
                || !device.equals(replay.device()) || !channel.equals(replay.channel())) {
                throw VisionTemplateService.conflict();
            }
            return replay.taskId();
        }
        access.requireCurrent(release);
        var active = records.active(release, device, channel);
        if (active != null && actor != 1 && !owner.equals(active.owner())) throw VisionTemplateService.conflict();
        String taskId;
        if (active == null) {
            access.requireOnline(device, channel);
            taskId = pipelines.create(actor, "template-" + digest,
                new VisionPipelineTaskService.Request(release, device, channel));
        } else {
            taskId = active.taskId();
        }
        records.remember(actor, digest, taskId);
        return taskId;
    }

    @Transactional
    public String control(long actor, String taskId, Action action) {
        if (!templates.lock()) throw VisionTemplateService.denied();
        var task = records.task(taskId);
        if (task == null || !task.taskId().equals(taskId)) throw VisionTemplateService.denied();
        if (actor == 1) {
            access.requireEnabled(actor);
            if (!templates.released(task.release())) throw VisionTemplateService.denied();
        } else {
            if (!Long.toString(actor).equals(task.owner())) throw VisionTemplateService.denied();
            access.requireUse(actor, task.release(), task.device(), task.channel());
        }
        var command = new BizTaskCommandDTO();
        command.setTaskId(taskId);
        command.setActorType("USER");
        command.setActorId(Long.toString(actor));
        command.setExpectedVersion(task.version());
        command.setCommand(action.name());
        switch (action) {
            case PAUSE -> tasks.pause(command);
            case RESUME -> {
                access.requireOnline(task.device(), task.channel());
                tasks.resume(command);
            }
            case STOP -> tasks.cancel(command);
        }
        return taskId;
    }

    @Transactional(readOnly = true)
    public VisionTemplateTaskManager.Page page(long actor, int page, int size) {
        access.requireEnabled(actor);
        return records.page(VisionReleaseService.SITE, actor, access.hasCapturePermissions(actor), page, size);
    }
}
