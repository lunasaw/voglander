package io.github.lunasaw.voglander.service.vision;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskQueryDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.repository.vision.VisionEventStore;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;

@Service
@ConditionalOnProperty(prefix = "voglander.vision", name = {"enabled", "fixture-tasks-enabled"}, havingValue = "true")
public class VisionTaskApplicationService {
    private final BizTaskCreateService creator;
    private final BizTaskManager tasks;
    private final VisionEventStore observations;
    private final LoopbackVisionTaskInput input;

    VisionTaskApplicationService(BizTaskCreateService creator, BizTaskManager tasks, VisionEventStore observations,
        LoopbackVisionTaskInput input) {
        this.creator = creator;
        this.tasks = tasks;
        this.observations = observations;
        this.input = input;
    }

    public JSONObject provision() throws IOException, InterruptedException { return input.provision(); }

    public boolean supportsOnvif() { return input.supportsOnvif(); }

    public List<JSONObject> channels() { return input.options(); }

    public String create(String owner, String key, VisionTaskCommands.Request request) {
        var command = VisionTaskCommands.create(request, owner, key, Instant.now(), ZoneId.systemDefault());
        var accepted = creator.findAcceptedReplay(command);
        if (accepted != null) return accepted.getTaskId();
        if (request.onvifDeviceId() != null) input.validateOnvif(request.onvifDeviceId());
        var selected = VisionTaskCommands.normalizedChannels(request.channelIds());
        if (!selected.isEmpty()) {
            var registered = channels().stream().map(row -> row.getString("channelId")).collect(java.util.stream.Collectors.toSet());
            if (!registered.containsAll(selected)) throw new ServiceException(ServiceExceptionEnum.TASK_PAYLOAD_INVALID);
        }
        return creator.create(command).getTaskId();
    }

    public record Page(long total, List<Summary> items) {}

    public Page list(String owner, int page, int size) {
        var query = new BizTaskQueryDTO();
        query.setTaskType(VisionTaskHandler.TYPE);
        var result = tasks.getPage(query, scope(owner), page, size);
        return new Page(result.getTotal(), result.getRecords().stream().map(Summary::of).toList());
    }

    public Summary detail(String owner, String taskId) { return Summary.of(require(owner, taskId)); }

    public JSONObject batch(String owner, String taskId, String executionId) {
        require(owner, taskId);
        return observations.batch(taskId, executionId).map(JSON::parseObject)
            .orElseThrow(() -> new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND));
    }

    public List<JSONObject> rounds(String owner, String taskId, int size) {
        require(owner, taskId);
        return observations.history(taskId, size).stream().map(row -> {
            var batch = JSON.parseObject(row.resultJson());
            var summary = batch.getJSONObject("summary");
            summary.put("id", row.executionId());
            summary.put("tested", batch.getJSONArray("results").stream().map(value -> (JSONObject) value)
                .filter(unit -> "MISS".equals(unit.getString("verdict")) || "HIT".equals(unit.getString("verdict")))
                .map(unit -> unit.getString("deviceId") + ":" + unit.getString("channelId")).distinct().toList());
            return summary;
        }).toList();
    }

    public List<JSONObject> events(String owner, String taskId, long offset, int size) {
        require(owner, taskId);
        return observations.events(taskId, offset, size).stream().map(row -> JSON.parseObject(row.eventJson())).toList();
    }

    public record EventPage(List<JSONObject> items, String before) {}

    public EventPage eventPage(String owner, String taskId, String before, int size) {
        require(owner, taskId);
        var rows = observations.recentEvents(taskId, before, size + 1);
        var items = rows.stream().limit(size).map(row -> JSON.parseObject(row.eventJson())).toList();
        return new EventPage(items, rows.size() > size ? rows.get(size - 1).eventId() : null);
    }

    public JSONObject preview(String owner, String taskId, String eventId, String sdp)
        throws IOException, InterruptedException {
        require(owner, taskId);
        var event = observations.event(taskId, eventId).map(JSON::parseObject)
            .orElseThrow(() -> new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND));
        var batch = observations.batch(taskId, event.getString("executionId")).map(JSON::parseObject)
            .orElseThrow(() -> new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND));
        String unit = VisionPreviewSource.match(event, batch);
        if (unit == null) throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        return input.preview(unit, sdp);
    }

    public Summary stop(String owner, String taskId) {
        var current = require(owner, taskId);
        var command = new BizTaskCommandDTO();
        command.setTaskId(taskId);
        command.setExpectedVersion(current.getVersion());
        command.setCommand("CANCEL");
        command.setActorType("USER");
        command.setActorId(owner);
        return Summary.of(tasks.cancel(command));
    }

    private BizTaskDTO require(String owner, String taskId) {
        BizTaskDTO result = tasks.getByTaskId(taskId, scope(owner));
        if (result == null) throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        return result;
    }

    private static BizTaskAccessScopeDTO scope(String owner) {
        if (owner == null || owner.isBlank()) throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
        var scope = BizTaskAccessScopeDTO.owner("USER", owner);
        scope.setAllowedTaskTypes(Set.of(VisionTaskHandler.TYPE));
        return scope;
    }

    public record Summary(String id, String name, String mode, String state, Long progressCurrent, Long progressTotal,
        Integer plannedCount, Integer successful, Integer failed, Integer missed, Integer cancelled,
        String lastExecutionId, JSONObject result, String lastFailure) {
        static Summary of(BizTaskDTO task) {
            return new Summary(task.getTaskId(), task.getTaskName(), task.getTaskMode(), task.getState(),
                task.getProgressCurrent(), task.getProgressTotal(), task.getPlannedCount(), task.getSuccessCount(),
                task.getFailedCount(), task.getMissedCount(), task.getCancelledCount(), task.getLastExecutionId(),
                task.getResultSummary() == null ? null : JSON.parseObject(task.getResultSummary()), task.getLastFailureMessage());
        }
    }
}
