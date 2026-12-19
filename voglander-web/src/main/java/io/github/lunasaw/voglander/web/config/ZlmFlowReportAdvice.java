package io.github.lunasaw.voglander.web.config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.Type;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONReader;
import io.github.lunasaw.voglander.common.event.ZlmFlowReport;
import io.github.lunasaw.voglander.common.event.ZlmFlowReport.Rejection;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.FlowReportParam;
import io.github.lunasaw.voglander.service.stream.ZlmFlowProperties;
import io.github.lunasaw.zlm.hook.controller.ZlmHookController;
import io.github.lunasaw.zlm.hook.param.OnFlowReportHookParam;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/** Preserve the SDK's binding and response but never pass its logger any client fields. */
@RestControllerAdvice(assignableTypes = ZlmHookController.class)
class ZlmFlowReportAdvice extends RequestBodyAdviceAdapter {
    private static final int MAX_OBSERVATION_BYTES = 64 * 1024;
    private final ZlmFlowProperties properties;

    ZlmFlowReportAdvice(ObjectProvider<ZlmFlowProperties> properties) {
        this.properties = properties.getIfAvailable();
    }

    @Override
    public boolean supports(MethodParameter method, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        return method.getDeclaringClass() == ZlmHookController.class && method.getMethod() != null
            && method.getMethod().getName().equals("onFlowReport") && type == OnFlowReportHookParam.class;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter method, Type type,
                                           Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        if (properties == null || !properties.configured()
            || input.getHeaders().getContentLength() > MAX_OBSERVATION_BYTES) {
            return input;
        }
        // The SDK uses primitives. Retain bounded evidence of presence and wire types for this request
        // only. Replay the exact input to the original converter, including an oversized chunked body.
        InputStream stream = input.getBody();
        byte[] prefix = stream.readNBytes(MAX_OBSERVATION_BYTES + 1);
        InputStream replay = new ByteArrayInputStream(prefix);
        if (prefix.length > MAX_OBSERVATION_BYTES) replay = new SequenceInputStream(replay, stream);
        return new CapturedBody(input.getHeaders(), replay, prefix);
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage input, MethodParameter method, Type type,
                                Class<? extends HttpMessageConverter<?>> converter) {
        if (body == null) return null;
        if (properties == null) return new FlowReportParam(null);
        if (!properties.configured()) return new FlowReportParam(ZlmFlowReport.rejected(Rejection.CONFIGURATION));
        if (!(input instanceof CapturedBody captured) || captured.prefix.length > MAX_OBSERVATION_BYTES) {
            return new FlowReportParam(ZlmFlowReport.rejected(Rejection.INVALID));
        }
        return new FlowReportParam(classify(captured.prefix, (OnFlowReportHookParam) body));
    }

    private ZlmFlowReport classify(byte[] bytes, OnFlowReportHookParam bound) {
        try {
            var fields = JSON.parseObject(bytes, JSONReader.Feature.DuplicateKeyValueAsArray);
            String id = bound.getMediaServerId();
            if (id == null || id.isBlank() || id.length() > ZlmFlowProperties.MAX_SERVER_ID
                || !id.equals(fields.get("mediaServerId"))
                || !Boolean.valueOf(bound.isPlayer()).equals(fields.get("player"))
                || !Integer.valueOf(bound.getTotalBytes()).equals(fields.get("totalBytes"))
                || !Integer.valueOf(bound.getDuration()).equals(fields.get("duration"))
                || bound.getDuration() < 0 || bound.getTotalBytes() < 0) {
                return ZlmFlowReport.rejected(Rejection.INVALID);
            }
            String alias = properties.aliasFor(id);
            if (alias == null) return ZlmFlowReport.rejected(Rejection.UNKNOWN_NODE);
            return new ZlmFlowReport(alias, bound.isPlayer(), bound.getTotalBytes(), bound.getDuration(), null);
        } catch (RuntimeException failure) {
            // An observation that cannot be verified must not override a successful SDK binding.
            return ZlmFlowReport.rejected(Rejection.INVALID);
        }
    }

    private record CapturedBody(HttpHeaders headers, InputStream stream, byte[] prefix) implements HttpInputMessage {
        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }

        @Override
        public InputStream getBody() {
            return stream;
        }
    }
}
