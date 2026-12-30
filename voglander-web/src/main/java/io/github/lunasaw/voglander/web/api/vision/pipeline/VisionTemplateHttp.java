package io.github.lunasaw.voglander.web.api.vision.pipeline;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONReader;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationValidationException;
import io.github.lunasaw.voglander.service.vision.runtime.VisionRuntimeException;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Local binding and errors. Do not expose a worker or database diagnostic in the business response. */
@RequiredArgsConstructor
abstract class VisionTemplateHttp {
    private final AuthenticatedUserResolver authentication;
    private final Validator validator;

    long actor(String bearer) {
        var user = authentication.resolveBearer(bearer);
        if (!Integer.valueOf(1).equals(user.getStatus())) {
            throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
        }
        return user.getId();
    }

    // Enforce the exact JSON shape before conversion, including string IDs and non-coercible flags.
    <T extends Record> T body(byte[] bytes, Class<T> type) {
        if (bytes == null || bytes.length == 0 || bytes.length > 8192) throw invalid();
        try {
            JSONObject input = JSON.parseObject(bytes, JSONReader.Feature.DuplicateKeyValueAsArray);
            var fields = type.getRecordComponents();
            if (input == null || input.size() != fields.length) throw invalid();
            for (var field : fields) {
                if (!field.getType().isInstance(input.get(field.getName()))) throw invalid();
            }
            var request = input.to(type);
            if (!validator.validate(request).isEmpty()) throw invalid();
            return request;
        } catch (JSONException malformed) {
            throw invalid();
        }
    }

    static ServiceException invalid() {
        return new ServiceException(ServiceExceptionEnum.PARAM_ERROR);
    }

    static String identifier(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,128}")) throw invalid();
        return value;
    }

    static <T> ResponseEntity<AjaxResult<T>> ok(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(data));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<AjaxResult<Void>> failure(Exception error) {
        int status = status(error);
        String message = switch (status) {
            case 400 -> "请求参数错误";
            case 401 -> "未登录或 token 已过期";
            case 403 -> "无权访问";
            case 404 -> "资源不存在";
            case 409 -> "当前状态不允许该操作";
            default -> "服务暂不可用";
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(AjaxResult.error(status, message));
    }

    private int status(Exception error) {
        if (error instanceof MethodArgumentTypeMismatchException || error instanceof HttpMessageNotReadableException) return 400;
        if (error instanceof OrchestrationValidationException) return 409;
        if (error instanceof VisionRuntimeException runtime && runtime.code() == VisionStableErrorCode.VISION_TASK_BLOCKED) {
            return 403;
        }
        if (error instanceof ServiceException business) {
            Integer code = business.getCode();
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
