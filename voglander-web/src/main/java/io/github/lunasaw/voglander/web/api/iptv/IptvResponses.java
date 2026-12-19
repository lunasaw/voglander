package io.github.lunasaw.voglander.web.api.iptv;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.BindException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@Slf4j
public abstract class IptvResponses {
    static <T> AjaxResult<T> ok(T data) {
        return AjaxResult.success("success", data);
    }

    static <T> AjaxResult<T> error(String message) {
        return AjaxResult.<T>error(message).setData(null);
    }

    @ExceptionHandler({IllegalArgumentException.class, BindException.class,
        MethodArgumentTypeMismatchException.class, ServletRequestBindingException.class})
    public AjaxResult<Void> invalid() {
        return error("参数错误");
    }

    @ExceptionHandler(Exception.class)
    public AjaxResult<Void> failed(Exception ex) {
        log.error("IPTV 操作失败 errorType={}", ex.getClass().getSimpleName());
        return error("IPTV 操作失败");
    }
}
