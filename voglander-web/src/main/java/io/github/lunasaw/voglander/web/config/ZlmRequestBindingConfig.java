package io.github.lunasaw.voglander.web.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.zlm.api.controller.ZlmApiController;
import io.github.lunasaw.zlm.entity.StreamFfmpegItem;
import io.github.lunasaw.zlm.entity.StreamPusherItem;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractHttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

/** 兼容 ZLM starter 1.0.12 缺失的请求构造器元数据和会话查询参数名。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "zlm.enable", havingValue = "true")
public class ZlmRequestBindingConfig implements WebMvcConfigurer {

    @Override
    public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        converters.add(0, new ZlmRequestConverter());
    }

    @Bean
    SmartInitializingSingleton zlmSessionFilterBinding(RequestMappingHandlerAdapter adapter) {
        // WebMvcConfigurer 添加的解析器排在内置 @RequestParam 之后，无法处理 SDK 的匿名参数。
        return () -> {
            var resolvers = new ArrayList<>(adapter.getArgumentResolvers());
            resolvers.add(0, new SessionFilterResolver());
            adapter.setArgumentResolvers(resolvers);
        };
    }

    private static final class SessionFilterResolver implements HandlerMethodArgumentResolver {
        @Override
        public boolean supportsParameter(MethodParameter parameter) {
            return parameter.getDeclaringClass() == ZlmApiController.class
                && parameter.getMethod() != null && "getAllSession".equals(parameter.getMethod().getName())
                && parameter.getParameterType() == String.class && parameter.getMethod().getParameterCount() == 2;
        }

        @Override
        public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container,
                                      NativeWebRequest request, WebDataBinderFactory factory) {
            return request.getParameter(parameter.getParameterIndex() == 0 ? "localPort" : "peerIp");
        }
    }

    private static final class ZlmRequestConverter extends AbstractHttpMessageConverter<Object> {
        ZlmRequestConverter() {
            super(MediaType.APPLICATION_JSON, new MediaType("application", "*+json"));
        }

        @Override
        protected boolean supports(Class<?> type) {
            return type == StreamFfmpegItem.class || type == StreamPusherItem.class;
        }

        @Override
        protected Object readInternal(Class<?> type, HttpInputMessage request) throws IOException {
            try {
                JSONObject body = JSON.parseObject(request.getBody());
                if (body == null) {
                    throw new HttpMessageNotReadableException("ZLM 请求体不能为空", request);
                }
                if (type == StreamFfmpegItem.class) {
                    StreamFfmpegItem item = new StreamFfmpegItem(body.getString("srcUrl"), body.getString("dstUrl"),
                        body.getInteger("timeoutMs"), body.getBoolean("enableHls"), body.getBoolean("enableMp4"));
                    item.setKey(body.getString("key"));
                    item.setFfmpegCmdKey(body.getString("ffmpegCmdKey"));
                    return item;
                }
                String vhost = body.getString(body.containsKey("vhost") ? "vhost" : "vHost");
                StreamPusherItem item = new StreamPusherItem(vhost, body.getString("schema"), body.getString("app"),
                    body.getString("stream"), body.getString("dstUrl"));
                item.setKey(body.getString("key"));
                item.setRetryCount(body.getInteger("retryCount"));
                item.setRtpType(body.getInteger("rtpType"));
                item.setTimeoutSec(body.getInteger("timeoutSec"));
                return item;
            } catch (JSONException | NumberFormatException ex) {
                throw new HttpMessageNotReadableException("ZLM 请求体格式错误", ex, request);
            }
        }

        @Override
        public boolean canWrite(Class<?> type, MediaType mediaType) {
            return false;
        }

        @Override
        protected void writeInternal(Object value, HttpOutputMessage output) {
            throw new UnsupportedOperationException("仅用于读取 ZLM 请求体");
        }
    }
}
