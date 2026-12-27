package io.github.lunasaw.voglander.web.api.event.controller;

import java.util.NoSuchElementException;

import io.github.lunasaw.voglander.client.domain.event.DeviceEventDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventPageDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.SessionPrincipal;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService;
import io.github.lunasaw.voglander.service.event.EventSessionUnauthorizedException;
import io.github.lunasaw.voglander.web.api.event.assembler.DeviceEventWebAssembler;
import io.github.lunasaw.voglander.web.api.event.vo.DeviceEventPageVO;
import io.github.lunasaw.voglander.web.api.event.vo.DeviceEventTypesVO;
import io.github.lunasaw.voglander.web.api.event.vo.DeviceEventVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Device Perception Events V1.0 read-only HTTP query controller (§03, §06).
 * Uses Bearer-only authentication via {@code JwtAuthInterceptor} and a controller-local
 * {@code @ExceptionHandler} to keep {@code GlobalExceptionHandler} untouched (API-01).
 */
@RestController
@RequestMapping("/api/v1/events")
@Tag(name = "设备感知事件 V1.0", description = "仅接受 Authorization: Bearer 与 Device:Device:Query 授权的只读查询接口。")
@RequiredArgsConstructor
@Slf4j
public class DeviceEventController {

    public static final String SESSION_ATTR = "voglander.deviceEvent.session";
    public static final String REQUIRED_PERMISSION = DeviceEventQueryService.REQUIRED_PERMISSION;

    private static final int MAX_ID_LENGTH = 64;

    private final DeviceEventQueryService queryService;
    private final DeviceEventWebAssembler assembler;

    @PostMapping("/page")
    @Operation(summary = "设备感知事件分页")
    public ResponseEntity<AjaxResult<DeviceEventPageVO>> page(
            HttpServletRequest request,
            @RequestBody(required = false) byte[] rawBody) {
        SessionPrincipal principal = requirePrincipal(request);
        rejectQueryParameters(request);
        requireJsonContentType(request);
        DeviceEventQueryDTO query = DeviceEventPageBodyParser.parse(rawBody);
        DeviceEventPageDTO result = queryService.page(principal, query);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.APPLICATION_JSON)
            .body(AjaxResult.success(assembler.toPageVO(result)));
    }

    @GetMapping("/types")
    @Operation(summary = "设备感知事件类型")
    public ResponseEntity<AjaxResult<DeviceEventTypesVO>> types(HttpServletRequest request) {
        requirePrincipal(request);
        rejectQueryParameters(request);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.APPLICATION_JSON)
            .body(AjaxResult.success(assembler.toTypesVO(queryService.listTypes())));
    }

    @GetMapping("/{eventId}")
    @Operation(summary = "设备感知事件详情")
    public ResponseEntity<AjaxResult<DeviceEventVO>> get(HttpServletRequest request, @PathVariable("eventId") String eventId) {
        SessionPrincipal principal = requirePrincipal(request);
        rejectQueryParameters(request);
        validateEventId(eventId);
        DeviceEventDTO event = queryService.getById(principal, eventId);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.APPLICATION_JSON)
            .body(AjaxResult.success(assembler.toVO(event)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<AjaxResult<Void>> reject(Exception failure) {
        if (failure instanceof UnauthorizedEventSessionException
                || failure instanceof EventSessionUnauthorizedException) {
            return reject(401, 401, "未登录或 token 已过期");
        }
        if (failure instanceof SecurityException) {
            return reject(403, 403, "无权限执行此操作");
        }
        if (failure instanceof NoSuchElementException) {
            return reject(404, 404, "事件不存在");
        }
        if (failure instanceof IllegalArgumentException
                || failure instanceof HttpMessageNotReadableException
                || failure instanceof HttpMediaTypeNotSupportedException
                || failure instanceof MethodArgumentNotValidException
                || failure instanceof ServletRequestBindingException
                || failure instanceof MethodArgumentTypeMismatchException) {
            return reject(400, 600001, "请求参数无效");
        }
        log.warn("设备感知事件查询失败，异常类型={}", failure.getClass().getSimpleName());
        return reject(500, 500, "操作失败");
    }

    private static ResponseEntity<AjaxResult<Void>> reject(int httpStatus, int code, String message) {
        return ResponseEntity.status(httpStatus)
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.APPLICATION_JSON)
            .body(AjaxResult.error(code, message));
    }

    private static void rejectQueryParameters(HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) {
            throw new IllegalArgumentException("query parameters are not supported");
        }
        String queryString = request.getQueryString();
        if (queryString != null && !queryString.isEmpty()) {
            throw new IllegalArgumentException("query string is not supported");
        }
    }

    private static void requireJsonContentType(HttpServletRequest request) {
        String rawContentType = request.getContentType();
        if (rawContentType == null || rawContentType.isBlank()) {
            throw new IllegalArgumentException("Content-Type must be application/json");
        }
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(rawContentType);
        } catch (InvalidMediaTypeException ex) {
            throw new IllegalArgumentException("invalid Content-Type", ex);
        }
        if (!MediaType.APPLICATION_JSON.getType().equalsIgnoreCase(mediaType.getType())
                || !MediaType.APPLICATION_JSON.getSubtype().equalsIgnoreCase(mediaType.getSubtype())) {
            throw new IllegalArgumentException("Content-Type must be application/json");
        }
    }

    private static SessionPrincipal requirePrincipal(HttpServletRequest request) {
        Object attr = request.getAttribute(SESSION_ATTR);
        if (!(attr instanceof JwtUtils.Session session)) {
            throw new UnauthorizedEventSessionException();
        }
        return new SessionPrincipal(session.userId(), session.id(), session.expiration());
    }

    private static void validateEventId(String eventId) {
        if (eventId == null || eventId.isEmpty() || eventId.isBlank() || eventId.length() > MAX_ID_LENGTH) {
            throw new IllegalArgumentException("invalid eventId");
        }
        for (int i = 0; i < eventId.length(); i++) {
            char c = eventId.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                throw new IllegalArgumentException("invalid eventId character");
            }
        }
    }

    private static final class UnauthorizedEventSessionException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
