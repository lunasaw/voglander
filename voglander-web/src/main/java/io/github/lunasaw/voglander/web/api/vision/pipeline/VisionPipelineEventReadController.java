package io.github.lunasaw.voglander.web.api.vision.pipeline;

import java.io.IOException;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager.Change;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineEventReadService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
@RequestMapping(ApiConstant.API_INDEX_V1 + "/vision/pipeline-tasks/{taskId}/events")
@Tag(name = "人员检测事件复核")
public class VisionPipelineEventReadController {
    private final AuthenticatedUserResolver authentication;
    private final VisionPipelineEventReadService events;

    public record EventVO(String eventId, String taskId, long observedTime, boolean beforeHasPerson,
                          boolean afterHasPerson, String evidenceStatus) {
        static EventVO from(Change event) {
            return new EventVO(event.eventId(), event.taskId(), event.observedAt().toEpochMilli(), event.before(),
                event.after(), event.status().name());
        }
    }

    public record EventListVO(List<EventVO> items, long total) {}

    @GetMapping
    @Operation(summary = "查询有复核授权的任务变化", description = "观测时间与事件号倒序。页码从 1 开始，每页 1 至 100 条，默认 20 条。")
    public ResponseEntity<AjaxResult<EventListVO>> list(
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("taskId") String taskId, @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
        @RequestParam(value = "pageSize", defaultValue = "20") int pageSize) {
        var page = events.page(authentication.resolveBearer(bearer).getId(), taskId, pageNum, pageSize);
        var result = new EventListVO(page.items().stream().map(EventVO::from).toList(), page.total());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(result));
    }

    @GetMapping("/{eventId}/original")
    @Operation(summary = "查看变化事件原图", description = "每次重验任务复核授权。已就绪时返回 JPEG，处理中 409，过期 410，不可用 503。")
    public ResponseEntity<byte[]> original(
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("taskId") String taskId, @PathVariable("eventId") String eventId, HttpServletResponse response) throws IOException {
        byte[] image = events.original(authentication.resolveBearer(bearer).getId(), taskId, eventId);
        // The repeatable JSON request filter sets a response charset even for a binary GET.
        response.setCharacterEncoding(null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG)
            .header("X-Content-Type-Options", "nosniff").contentLength(image.length).body(image);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<AjaxResult<Void>> reject(Exception failure) {
        if (failure instanceof MethodArgumentTypeMismatchException) return error(400, "请求参数错误");
        if (failure instanceof ServiceException service) {
            int code = service.getCode();
            if (code == ServiceExceptionEnum.PARAM_ERROR.getCode()) return error(400, "请求参数错误");
            if (code == ServiceExceptionEnum.LOGIN_REQUIRED.getCode() || code == ServiceExceptionEnum.TOKEN_EXPIRED.getCode()
                || code == ServiceExceptionEnum.TOKEN_INVALID.getCode()) return error(401, "未登录或 token 已过期");
            if (code == ServiceExceptionEnum.IMAGE_PERMISSION_DENIED.getCode()) return error(403, "无权访问");
            if (code == ServiceExceptionEnum.IMAGE_ASSET_NOT_FOUND.getCode()) return error(404, "资源不存在");
            if (code == ServiceExceptionEnum.IMAGE_ASSET_STATE_CONFLICT.getCode()) return error(409, "当前状态不允许该操作");
            if (code == ServiceExceptionEnum.IMAGE_ASSET_GONE.getCode()) return error(410, "原图已过期");
        }
        log.warn("人员检测复核暂不可用，异常类型={}", failure.getClass().getSimpleName());
        return error(503, "服务暂不可用");
    }

    private static ResponseEntity<AjaxResult<Void>> error(int status, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
            .body(AjaxResult.error(status, message));
    }
}
