package io.github.lunasaw.voglander.web.api.sse.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.sse.DeviceEventSseDeploymentGuard;
import io.github.lunasaw.voglander.service.sse.SseDeliveryAuthorizer;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.sse.SseSubscriptionContext;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping(ApiConstant.API_INDEX_V1 + "/stream")
@Tag(name = "SSE 实时事件")
public class SseController {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String SSE_CONTENT_TYPE = "text/event-stream;charset=UTF-8";
    private static final String JSON_CONTENT_TYPE = "application/json;charset=UTF-8";
    private static final int MAX_LAST_EVENT_ID_LOG_LENGTH = 128;

    private final SseEventBus sseEventBus;
    private final AuthenticatedUserResolver authenticatedUserResolver;
    private final DeviceEventSseDeploymentGuard deploymentGuard;

    public SseController(SseEventBus sseEventBus, AuthenticatedUserResolver authenticatedUserResolver) {
        this(sseEventBus, authenticatedUserResolver, null);
    }

    @Autowired
    public SseController(SseEventBus sseEventBus,
                         AuthenticatedUserResolver authenticatedUserResolver,
                         @Autowired(required = false) DeviceEventSseDeploymentGuard deploymentGuard) {
        this.sseEventBus = sseEventBus;
        this.authenticatedUserResolver = authenticatedUserResolver;
        this.deploymentGuard = deploymentGuard;
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "订阅实时事件流")
    public SseEmitter subscribe(
            @Parameter(description = "登录用户可订阅任意非空主题或主题前缀，多个值用逗号分隔，事件按用户授权投递。保留命名空间 event 仅允许精确订阅 event.created 或 event.updated。")
            @RequestParam(defaultValue = "device,live,alarm") String topics,
            @RequestParam(required = false) String token) {
        ServletRequestAttributes servletAttrs = currentServletAttributes();
        HttpServletRequest request = servletAttrs != null ? servletAttrs.getRequest() : null;
        HttpServletResponse response = servletAttrs != null ? servletAttrs.getResponse() : null;

        String effectiveToken = resolveRawToken(token, request);
        UserDTO actor = authenticatedUserResolver.resolveToken(effectiveToken);

        Set<String> topicSet = parseTopics(topics);
        for (String topic : topicSet) {
            if (isForbiddenEventNamespaceTopic(topic)) {
                writeJsonRejection(response, HttpServletResponse.SC_FORBIDDEN, 403, "无权限订阅该事件主题");
                return null;
            }
        }

        if (deploymentGuard != null && containsDeviceEventTopic(topicSet) && !deploymentGuard.isEventSsePermitted()) {
            writeJsonRejection(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, 503, "事件实时推送当前不可用");
            return null;
        }

        JwtUtils.Session session = JwtUtils.parseSession(effectiveToken);
        String sessionId = null;
        Instant expiresAt = null;
        if (session != null && Long.valueOf(session.userId()).equals(actor.getId())) {
            sessionId = session.id();
            expiresAt = session.expiration();
        }

        if (request != null) {
            String lastEventId = sanitizeLastEventId(request.getHeader("Last-Event-ID"));
            if (lastEventId != null) {
                log.debug("SSE subscribe diagnostic: userId={}, lastEventId={} (server replay disabled)",
                    actor.getId(), lastEventId);
            }
        }

        SseSubscriptionContext context = SseSubscriptionContext.authorized(
            actor.getId().toString(), topicSet, sessionId, expiresAt);
        SseEmitter emitter = sseEventBus.register(context);

        if (response != null) {
            response.setContentType(SSE_CONTENT_TYPE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Accel-Buffering", "no");
        }
        return emitter;
    }

    static boolean isForbiddenEventNamespaceTopic(String rawTopic) {
        if (!StringUtils.hasText(rawTopic)) {
            return false;
        }
        String trimmed = rawTopic.trim();
        if (DeviceEventCommittedAppEvent.EVENT_TOPIC_NAMESPACE.equals(trimmed)) {
            return true;
        }
        if (trimmed.startsWith(DeviceEventCommittedAppEvent.EVENT_TOPIC_NAMESPACE + ".")) {
            return !SseDeliveryAuthorizer.isDeviceEventTopic(trimmed);
        }
        return false;
    }

    private static boolean containsDeviceEventTopic(Set<String> topicSet) {
        for (String topic : topicSet) {
            if (SseDeliveryAuthorizer.isDeviceEventTopic(topic)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> parseTopics(String topics) {
        Set<String> result = new LinkedHashSet<>();
        if (topics == null) {
            return result;
        }
        for (String raw : topics.split(",")) {
            if (StringUtils.hasText(raw)) {
                result.add(raw.trim());
            }
        }
        return result;
    }

    private static String resolveRawToken(String queryToken, HttpServletRequest request) {
        if (StringUtils.hasText(queryToken)) {
            return queryToken.trim();
        }
        if (request == null) {
            return null;
        }
        String authorization = request.getHeader("Authorization");
        if (StringUtils.hasText(authorization) && authorization.startsWith(BEARER_PREFIX)) {
            return authorization.substring(BEARER_PREFIX.length()).trim();
        }
        return null;
    }

    private static ServletRequestAttributes currentServletAttributes() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        return attrs instanceof ServletRequestAttributes sra ? sra : null;
    }

    private static void writeJsonRejection(HttpServletResponse response, int httpStatus, int code, String message) {
        if (response == null) {
            throw new ServiceException(code, message);
        }
        Map<String, Object> body = new LinkedHashMap<>(2);
        body.put("code", code);
        body.put("msg", message);
        response.setStatus(httpStatus);
        response.setContentType(JSON_CONTENT_TYPE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        try {
            response.getWriter().write(JSON.toJSONString(body));
            response.getWriter().flush();
        } catch (IOException ex) {
            log.warn("SSE rejection JSON write failed: status={}, code={}", httpStatus, code);
        }
    }

    private static String sanitizeLastEventId(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_LAST_EVENT_ID_LOG_LENGTH));
        for (int i = 0; i < raw.length() && sb.length() < MAX_LAST_EVENT_ID_LOG_LENGTH; i++) {
            char c = raw.charAt(i);
            if (!Character.isISOControl(c)) {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? null : cleaned;
    }
}
