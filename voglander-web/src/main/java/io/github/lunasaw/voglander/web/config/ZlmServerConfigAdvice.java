package io.github.lunasaw.voglander.web.config;

import java.util.List;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.zlm.api.controller.ZlmApiController;
import io.github.lunasaw.zlm.entity.ServerNodeConfig;
import io.github.lunasaw.zlm.entity.ServerResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** The SDK models keys from several ZLM versions. Only publish settings provided by this node. */
@RestControllerAdvice(assignableTypes = ZlmApiController.class)
@ConditionalOnProperty(name = "zlm.enable", havingValue = "true")
class ZlmServerConfigAdvice implements ResponseBodyAdvice<Object> {
    @Override
    public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
        return method.getDeclaringClass() == ZlmApiController.class && method.getMethod() != null
            && method.getMethod().getName().equals("getServerConfig");
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter method, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converter,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (!(body instanceof ServerResponse<?> source) || !Integer.valueOf(0).equals(source.getCode())
            || !(source.getData() instanceof List<?> items) || items.isEmpty()) {
            return body;
        }
        // Use the SDK's dotted wire names. Omit absent properties, preserving empty strings and the envelope.
        var result = new ServerResponse<List<?>>();
        result.setCode(source.getCode());
        result.setMsg(source.getMsg());
        result.setResult(source.getResult());
        result.setData(items.stream().map(item -> item instanceof ServerNodeConfig config ? JSONObject.from(config) : item).toList());
        return result;
    }
}
