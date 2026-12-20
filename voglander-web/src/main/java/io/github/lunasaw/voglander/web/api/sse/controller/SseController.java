package io.github.lunasaw.voglander.web.api.sse.controller;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.server.ResponseStatusException;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.sse.SseSubscriptionContext;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping(ApiConstant.API_INDEX_V1 + "/stream")
@Tag(name = "SSE 实时事件")
public class SseController {

    private final SseEventBus sseEventBus;
    private final AuthenticatedUserResolver authenticatedUserResolver;

    @Autowired
    public SseController(SseEventBus sseEventBus, AuthenticatedUserResolver authenticatedUserResolver) {
        this.sseEventBus = sseEventBus;
        this.authenticatedUserResolver = authenticatedUserResolver;
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "订阅实时事件流")
    public SseEmitter subscribe(
            @Parameter(description = "登录用户可订阅任意非空主题或主题前缀，多个值用逗号分隔。onviflab 主题需额外权限，事件按用户授权投递。")
            @RequestParam(defaultValue = "device,live,alarm") String topics,
            @RequestParam(required = false) String token) {
        UserDTO actor = authenticatedUserResolver.resolveToken(token);
        Set<String> topicSet = new HashSet<>(Arrays.asList(topics.split(",")));
        boolean lab = topicSet.stream().map(String::trim).anyMatch(t -> t.equals("onviflab") || t.startsWith("onviflab."));
        if (lab && (actor.getPermissions() == null || !actor.getPermissions().contains("Media:Onvif:List"))) {
            throw new TopicForbidden();
        }
        SseSubscriptionContext context = SseSubscriptionContext.authorized(actor.getId().toString(), topicSet);
        return sseEventBus.register(context);
    }

    public static final class TopicForbidden extends ResponseStatusException {
        private TopicForbidden() {
            super(HttpStatus.FORBIDDEN, "无 ONVIF Lab 访问权限");
        }
    }

    @ExceptionHandler(TopicForbidden.class)
    ResponseEntity<AjaxResult<Void>> topicForbidden(TopicForbidden denied) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
            .body(AjaxResult.error(HttpStatus.FORBIDDEN.value(), denied.getReason()));
    }
}
