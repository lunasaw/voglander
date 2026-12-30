package io.github.lunasaw.voglander.web.api.vision.pipeline;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager.Summary;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService;

/** Sparse wire projection. An unobserved frame is distinct from a negative detection. */
final class VisionTemplateTaskAssembler {
    private VisionTemplateTaskAssembler() { }

    static JSONObject item(Summary summary) {
        var task = summary.identity();
        var item = JSONObject.of("taskId", task.taskId(), "releaseId", task.release(),
            "templateName", VisionTemplateService.displayName(summary.templateId(), summary.templateName(), summary.revision()),
            "deviceId", task.device(), "channelId", task.channel(),
            "deviceName", summary.deviceName(), "channelName", summary.channelName(), "status", status(summary),
            "health", summary.health(), "canControl", summary.canControl(), "canReview", summary.canReview());
        if (summary.observedTime() != null && summary.hasPerson() != null) {
            item.put("lastAnalysisTime", summary.observedTime());
            item.put("hasPerson", summary.hasPerson());
        }
        if ("DEGRADED".equals(summary.health())) item.put("reason", "分析暂时不可用");
        if ("BLOCKED".equals(summary.health())) item.put("reason", "通道不可用");
        if (summary.canReview() && summary.latestEvent() != null) {
            item.put("latestEvent", VisionPipelineEventReadController.EventVO.from(summary.latestEvent()));
        }
        return item;
    }

    private static String status(Summary summary) {
        return switch (summary.state()) {
            case "RUNNING" -> "PENDING".equals(summary.executionState()) ? "ACCEPTED" : "RUNNING";
            case "PAUSED" -> "PAUSED";
            case "CANCELLING" -> "STOPPING";
            case "CANCELLED", "COMPLETED" -> "STOPPED";
            default -> "FAILED";
        };
    }
}
