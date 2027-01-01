package io.github.lunasaw.voglander.web.api.vision.pipeline;

import static io.github.lunasaw.voglander.web.api.vision.pipeline.PluginFlowRequest.*;
import static io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateHttp.invalid;
import static io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateHttp.ok;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowAccess;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowInstances;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowTasks;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowValidationException;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations;
import io.github.lunasaw.voglander.service.vision.runtime.VisionRuntimeException;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Administrator-only companion API. Legacy management, template and rehearsal routes retain their own contracts. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/vision/plugin-flows")
public class PluginFlowController {
    private final AuthenticatedUserResolver authentication;
    private final Validator validator;
    private final PluginFlowAccess access;
    private final PluginFlowTasks tasks;
    private final PluginFlowInstances instances;

    private long actor(HttpServletRequest request, String... queryFields) {
        var user = authentication.resolveBearer(request.getHeader("Authorization"));
        if (!Long.valueOf(1).equals(user.getId()) || !Integer.valueOf(1).equals(user.getStatus())) {
            throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
        }
        query(request, queryFields);
        return user.getId();
    }

    private Draft read(Object input) {
        var draft = draft(input);
        if (!validator.validate(draft).isEmpty()) throw invalid();
        return draft;
    }

    @GetMapping("/catalog")
    @Operation(summary = "获取本机插件版本、执行资格和在线设备通道")
    public ResponseEntity<AjaxResult<PluginFlowView.Catalog>> catalog(HttpServletRequest request) {
        return ok(PluginFlowView.catalog(access.catalog(actor(request))));
    }

    @PostMapping("/validate")
    @Operation(summary = "检查插件图、实例和通道，不保存或运行任务")
    public ResponseEntity<AjaxResult<PluginFlowView.Check>> validate(HttpServletRequest request) {
        long actor = actor(request);
        return ok(PluginFlowView.check(tasks.validate(actor, read(VisionPipelineJson.read(request)).request())));
    }

    @PostMapping("/tasks")
    @Operation(summary = "按请求标识创建任务并返回首次执行")
    public ResponseEntity<AjaxResult<PluginFlowView.Accepted>> create(HttpServletRequest request) {
        long actor = actor(request);
        var body = fields(VisionPipelineJson.read(request), "task", "requestId");
        var result = tasks.create(actor, requestId(body), read(body.get("task")).request());
        return ok(new PluginFlowView.Accepted(result.taskId(), result.releaseId(), result.executionId()));
    }

    @GetMapping("/tasks")
    @Operation(summary = "按任务关键词、插件及版本查询设计器与人员模板任务")
    public ResponseEntity<AjaxResult<PluginFlowView.Page>> tasks(HttpServletRequest request,
        @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
        @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
        @RequestParam(name = "keyword", required = false) String keyword,
        @RequestParam(name = "pluginId", required = false) String plugin,
        @RequestParam(name = "version", required = false) String version) {
        long actor = actor(request, "pageNum", "pageSize", "keyword", "pluginId", "version");
        if (pageNum < 1 || pageSize < 1 || pageSize > 100 || keyword != null && keyword.length() > 128
            || version != null && (plugin == null || version.length() > 48)) throw invalid();
        var result = tasks.list(actor, new PluginFlowTasks.Query(pageNum, pageSize, keyword,
            plugin == null ? null : id(plugin), version));
        return ok(new PluginFlowView.Page(result.items().stream().map(PluginFlowView::task).toList(), result.total()));
    }

    @GetMapping("/tasks/{taskId}")
    @Operation(summary = "读取已保存任务图、执行和本机近期节点调用")
    public ResponseEntity<AjaxResult<PluginFlowView.Detail>> detail(HttpServletRequest request,
        @PathVariable("taskId") String taskId, @RequestParam(name = "executionId", required = false) String execution) {
        long actor = actor(request, "executionId");
        return ok(PluginFlowView.detail(tasks.detail(actor, id(taskId), execution == null ? null : id(execution))));
    }

    @PostMapping("/tasks/{taskId}/control")
    @Operation(summary = "检查版本后暂停、恢复或停止设计器任务")
    public ResponseEntity<AjaxResult<PluginFlowView.Controlled>> taskControl(HttpServletRequest request,
        @PathVariable("taskId") String taskId) {
        long actor = actor(request);
        var input = control(VisionPipelineJson.read(request));
        tasks.control(actor, id(taskId), input.action(), input.expectedVersion());
        return ok(new PluginFlowView.Controlled(taskId));
    }

    @GetMapping("/instances/{instanceId}")
    @Operation(summary = "读取本机共享实例、影响与可用操作")
    public ResponseEntity<AjaxResult<PluginFlowView.Instance>> instance(HttpServletRequest request,
        @PathVariable("instanceId") String instanceId) {
        return ok(PluginFlowView.instance(instances.read(actor(request), id(instanceId))));
    }

    @PostMapping("/instances/{instanceId}/control")
    @Operation(summary = "确认共享影响后操作本机实例或重试指定失败")
    public ResponseEntity<AjaxResult<PluginFlowView.Result>> instanceControl(HttpServletRequest request,
        @PathVariable("instanceId") String instanceId) {
        long actor = actor(request);
        var input = command(VisionPipelineJson.read(request));
        var result = instances.control(actor, id(instanceId), input.requestId(), input.action(), input.expectedRevision(),
            input.retryOf(), true);
        return ok(new PluginFlowView.Result(instanceId, PluginFlowView.operation(result, true)));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<AjaxResult<Void>> failure(Exception error) {
        int status = status(error);
        String message = switch (status) {
            case 400 -> "请求参数错误";
            case 401 -> "未登录或登录已过期";
            case 403 -> "无权访问";
            case 404 -> "资源不存在";
            case 409 -> "状态冲突";
            default -> "服务暂不可用";
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(AjaxResult.error(status, message));
    }

    private static int status(Exception error) {
        if (error instanceof MethodArgumentTypeMismatchException) return 400;
        if (error instanceof VisionPluginOperations.Rejected rejected) return rejected.status();
        if (error instanceof PluginFlowValidationException e) {
            return e.problems().stream().anyMatch(p -> "PLUGIN_UNAVAILABLE".equals(p.code())
                || "CHANNEL_UNAVAILABLE".equals(p.code())) ? 409 : 400;
        }
        if (error instanceof VisionRuntimeException) return 409;
        if (error instanceof ServiceException e) {
            Integer code = e.getCode();
            if (code.equals(ServiceExceptionEnum.LOGIN_REQUIRED.getCode())) return 401;
            if (code.equals(ServiceExceptionEnum.PARAM_ERROR.getCode())) return 400;
            if (code.equals(ServiceExceptionEnum.TASK_PERMISSION_DENIED.getCode())) return 403;
            if (code.equals(ServiceExceptionEnum.TASK_NOT_FOUND.getCode())) return 404;
            if (code.equals(ServiceExceptionEnum.TASK_STATE_CONFLICT.getCode())
                || code.equals(ServiceExceptionEnum.IDEMPOTENCY_KEY_REUSED.getCode())) return 409;
        }
        return 503;
    }
}
