package io.github.lunasaw.voglander.service.vision;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.idempotency.IdempotencyKeyValidator;

/** Converts a template request to a stable, trusted task creation command. */
public final class VisionTaskCommands {
    private VisionTaskCommands() {}

    public record Request(VisionTaskTemplate template, String detector, String subject, Long periodSeconds,
        Instant begin, Instant end, Instant scheduledStart, Long durationSeconds) {}

    public static TaskCreateCommand create(Request request, String owner, String idempotencyKey, Instant now,
        ZoneId taskZone) {
        if (owner == null || owner.isBlank()) throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
        if (request == null || request.template() == null) throw invalid();
        IdempotencyKeyValidator.validateRequired(idempotencyKey);
        var payload = new JSONObject();
        payload.put("payloadVersion", VisionTaskTemplate.PAYLOAD_VERSION);
        payload.put("template", request.template().name());
        payload.put("detector", request.detector());
        if (request.subject() != null) payload.put("subject", request.subject());
        if (request.periodSeconds() != null) payload.put("periodSeconds", request.periodSeconds());
        if (request.begin() != null) payload.put("begin", request.begin().toString());
        if (request.end() != null) payload.put("end", request.end().toString());
        VisionTaskTemplate.Plan plan;
        try {
            plan = request.template().plan(request.detector(), request.subject(), request.periodSeconds(),
                request.begin(), request.end(), now);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }

        LocalDateTime start = null;
        LocalDateTime end = null;
        if (request.template() == VisionTaskTemplate.CONTINUOUS_LIVE) {
            if (request.scheduledStart() == null || request.durationSeconds() == null
                || request.durationSeconds() < plan.periodSeconds() || request.durationSeconds() > 8 * 3600L
                || request.scheduledStart().isAfter(now.plusSeconds(3600))) throw invalid();
            start = LocalDateTime.ofInstant(request.scheduledStart(), taskZone).withNano(0);
            end = start.plusSeconds(request.durationSeconds() - 1);
        } else if (request.scheduledStart() != null || request.durationSeconds() != null) {
            throw invalid();
        }
        String name = switch (plan.template()) {
            case SINGLE_LIVE -> "演练 · 单次在线检测";
            case CONTINUOUS_LIVE -> "演练 · 持续在线检测";
            case ARCHIVE -> "演练 · 录像检测";
        };
        return new TaskCreateCommand(VisionTaskHandler.TYPE, name, null, plan.runMode().name(), start, end,
            plan.periodSeconds(), payload, VisionTaskTemplate.PAYLOAD_VERSION, null, null, null,
            "USER", owner, null, idempotencyKey, 2);
    }

    private static ServiceException invalid() {
        return new ServiceException(ServiceExceptionEnum.TASK_PAYLOAD_INVALID);
    }
}
