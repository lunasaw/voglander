package io.github.lunasaw.voglander.service.vision;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.TreeSet;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.idempotency.IdempotencyKeyValidator;

/** Converts a template request to a stable, trusted task creation command. */
public final class VisionTaskCommands {
    private VisionTaskCommands() {}

    public record Request(VisionTaskTemplate template, String detector, String subject, Long periodSeconds,
        Instant begin, Instant end, Instant scheduledStart, Long durationSeconds, List<String> channelIds, String onvifDeviceId) {
        public Request(VisionTaskTemplate template, String detector, String subject, Long periodSeconds,
            Instant begin, Instant end, Instant scheduledStart, Long durationSeconds, List<String> channelIds) {
            this(template, detector, subject, periodSeconds, begin, end, scheduledStart, durationSeconds, channelIds, null);
        }
        public Request(VisionTaskTemplate template, String detector, String subject, Long periodSeconds,
            Instant begin, Instant end, Instant scheduledStart, Long durationSeconds) {
            this(template, detector, subject, periodSeconds, begin, end, scheduledStart, durationSeconds, null);
        }
    }

    static List<String> normalizedChannels(List<?> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > 128) throw invalid();
        var normalized = new TreeSet<String>();
        for (Object id : ids) {
            if (!(id instanceof String channel) || !channel.matches("[0-9]{20}")) throw invalid();
            normalized.add(channel);
        }
        return List.copyOf(normalized);
    }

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
        List<String> ids = normalizedChannels(request.channelIds());
        if (!ids.isEmpty()) payload.put("channelIds", ids);
        if (request.onvifDeviceId() != null) {
            validateOnvifSource(request.onvifDeviceId(), request.template(), request.detector(), ids);
            payload.put("onvifDeviceId", request.onvifDeviceId());
        }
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
        if (request.onvifDeviceId() != null) {
            name = plan.template() == VisionTaskTemplate.CONTINUOUS_LIVE
                ? "ONVIF · 持续人形检测" : "ONVIF · 单次人形检测";
        }
        return new TaskCreateCommand(VisionTaskHandler.TYPE, name, null, plan.runMode().name(), start, end,
            plan.periodSeconds(), payload, VisionTaskTemplate.PAYLOAD_VERSION, null, null, null,
            "USER", owner, null, idempotencyKey, 2);
    }

    static void validateOnvifSource(String id, VisionTaskTemplate template, String detector, List<String> channels) {
        if (!id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
            || template == VisionTaskTemplate.ARCHIVE || !"PERSON".equals(detector) || !channels.isEmpty()) throw invalid();
    }

    private static ServiceException invalid() {
        return new ServiceException(ServiceExceptionEnum.TASK_PAYLOAD_INVALID);
    }
}
