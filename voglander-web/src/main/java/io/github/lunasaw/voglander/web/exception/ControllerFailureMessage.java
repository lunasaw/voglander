package io.github.lunasaw.voglander.web.exception;

import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService.RuleDTO;
import io.github.lunasaw.voglander.web.api.image.ImageCollectionRegionRuleController;
import io.github.lunasaw.voglander.web.api.image.vo.ImageCollectionRegionRuleVO;
import jakarta.validation.ConstraintViolationException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.multipart.MultipartException;

/** 业务及专用异常由各自的处理器映射。这里仅保留请求输入错误的历史提示。 */
public final class ControllerFailureMessage {
    private static final String UNEXPECTED = "系统异常，请稍后重试";

    private ControllerFailureMessage() {
    }

    public static String forAdvice(Exception failure) {
        if (!isRequestError(failure)) return UNEXPECTED;
        String message = failure.getMessage();
        // Spring 在缺少请求体时把完整 Java 签名写入提示。只映射该方法旧返回类型，保留解析异常原文。
        if (failure instanceof HttpMessageNotReadableException && failure.getCause() == null && message != null
            && message.startsWith("Required request body is missing: ")
            && message.contains(" " + ImageCollectionRegionRuleController.class.getName() + ".create(")) {
            return message.replace(ImageCollectionRegionRuleVO.class.getName(), RuleDTO.class.getName());
        }
        return message;
    }

    public static String forAspect(Throwable failure) {
        if (failure instanceof RuntimeException runtime) {
            return forAdvice(runtime);
        }
        if (failure instanceof Exception checked && !isRequestError(checked)) {
            return UNEXPECTED;
        }
        // 切面原来为受检输入错误及 Exception 以外的 Throwable 添加此提示。
        return "系统异常: " + failure.getMessage();
    }

    private static boolean isRequestError(Exception failure) {
        return failure instanceof IllegalArgumentException
            || failure instanceof RequestJsonException
            || failure instanceof ConstraintViolationException
            || failure instanceof BindException
            || failure instanceof HttpMessageNotReadableException
            || failure instanceof MultipartException
            || (failure instanceof ErrorResponse response && response.getStatusCode().is4xxClientError());
    }
}
