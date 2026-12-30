package io.github.lunasaw.voglander.web.api.vision.pipeline;

import java.util.List;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplatePreviewService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateTaskService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/vision/pipeline-tasks")
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionTemplateTaskController extends VisionTemplateHttp {
    private final VisionTemplateTaskService tasks;
    private final VisionTemplatePreviewService previews;

    public VisionTemplateTaskController(AuthenticatedUserResolver authentication, Validator validator,
        VisionTemplateTaskService tasks, VisionTemplatePreviewService previews) {
        super(authentication, validator);
        this.tasks = tasks;
        this.previews = previews;
    }

    public record PreviewReq(String releaseId, String deviceId, String channelId) { }
    public record StartReq(String releaseId, String deviceId, String channelId, String idempotencyKey) { }
    public record ControlReq(@Pattern(regexp = "PAUSE|RESUME|STOP") String action) { }
    public record PreviewVO(long observedTime, boolean hasPerson, long elapsedMs, double confidence, String imageBase64) { }
    public record TaskIdVO(String taskId) { }
    public record TaskListVO(List<JSONObject> items, long total) { }

    @PostMapping("/preview")
    @Operation(summary = "获授权用户试算一帧，不创建任务或事件")
    public ResponseEntity<AjaxResult<PreviewVO>> preview(@RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestBody byte[] bytes) {
        long actor = actor(bearer);
        var req = body(bytes, PreviewReq.class);
        var result = previews.preview(actor, identifier(req.releaseId()), identifier(req.deviceId()), identifier(req.channelId()));
        return ok(new PreviewVO(result.observedTime(), result.hasPerson(), result.elapsedMs(), result.confidence(),
            result.imageBase64()));
    }

    @PostMapping
    @Operation(summary = "在授权通道启动任务，同账号同键同请求复用原任务")
    public ResponseEntity<AjaxResult<TaskIdVO>> start(@RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestBody byte[] bytes) {
        long actor = actor(bearer);
        var req = body(bytes, StartReq.class);
        return ok(new TaskIdVO(tasks.start(actor, identifier(req.releaseId()), identifier(req.deviceId()),
            identifier(req.channelId()), req.idempotencyKey())));
    }

    @GetMapping
    @Operation(summary = "按创建时间和任务号倒序查询本人或获准复核的任务，每页 1–100 条")
    public ResponseEntity<AjaxResult<TaskListVO>> list(@RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestParam(value = "pageNum", defaultValue = "1") int page,
        @RequestParam(value = "pageSize", defaultValue = "20") int size) {
        long actor = actor(bearer);
        if (page < 1 || size < 1 || size > 100) throw invalid();
        var result = tasks.page(actor, page, size);
        return ok(new TaskListVO(result.items().stream().map(VisionTemplateTaskAssembler::item).toList(), result.total()));
    }

    @PostMapping("/{taskId}/control")
    @Operation(summary = "本人在使用授权内暂停、恢复或停止单个任务，停止状态以列表回读为准")
    public ResponseEntity<AjaxResult<TaskIdVO>> control(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("taskId") String task, @RequestBody byte[] bytes) {
        long actor = actor(bearer);
        var req = body(bytes, ControlReq.class);
        return ok(new TaskIdVO(tasks.control(actor, identifier(task), VisionTemplateTaskService.Action.valueOf(req.action()))));
    }
}
