package io.github.lunasaw.voglander.web.api.event.controller;

import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventPageDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.SessionPrincipal;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService;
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

    private static final int DEFAULT_PAGE = 1;
    private static final int MAX_PAGE = 100_000;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;
    private static final int MAX_ID_LENGTH = 64;
    private static final long MIN_WIRE_MILLIS = -62_135_596_800_000L;
    private static final long MAX_WIRE_MILLIS = 253_402_300_799_999L;

    private static final Set<String> ALLOWED_PAGE_FIELDS = Set.of(
        "page", "size", "deviceId", "channelId", "protocol",
        "eventType", "eventMode", "status", "from", "to"
    );
    private static final Set<String> ALLOWED_PROTOCOLS = Set.of("GB28181", "ONVIF");
    private static final Set<String> ALLOWED_MODES = Set.of("INSTANT", "DURATION");
    private static final Set<String> ALLOWED_STATUSES = Set.of("OCCURRED", "ACTIVE", "ENDED", "UNKNOWN");

    private final DeviceEventQueryService queryService;
    private final DeviceEventWebAssembler assembler;

    @PostMapping(value = "/page", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "设备感知事件分页")
    public ResponseEntity<AjaxResult<DeviceEventPageVO>> page(HttpServletRequest request, @RequestBody JsonNode body) {
        rejectQueryParameters(request);
        SessionPrincipal principal = requirePrincipal(request);
        DeviceEventQueryDTO query = parseAndValidatePageBody(body);
        DeviceEventPageDTO result = queryService.page(principal, query);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(assembler.toPageVO(result)));
    }

    @GetMapping(value = "/types", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "设备感知事件类型")
    public ResponseEntity<AjaxResult<DeviceEventTypesVO>> types(HttpServletRequest request) {
        rejectQueryParameters(request);
        requirePrincipal(request);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(assembler.toTypesVO(queryService.listTypes())));
    }

    @GetMapping(value = "/{eventId}", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "设备感知事件详情")
    public ResponseEntity<AjaxResult<DeviceEventVO>> get(HttpServletRequest request, @PathVariable("eventId") String eventId) {
        rejectQueryParameters(request);
        SessionPrincipal principal = requirePrincipal(request);
        validateEventId(eventId);
        DeviceEventDTO event = queryService.getById(principal, eventId);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(assembler.toVO(event)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<AjaxResult<Void>> reject(Exception failure) {
        if (failure instanceof UnauthorizedEventSessionException) {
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

    private static SessionPrincipal requirePrincipal(HttpServletRequest request) {
        Object attr = request.getAttribute(SESSION_ATTR);
        if (!(attr instanceof JwtUtils.Session session)) {
            throw new UnauthorizedEventSessionException();
        }
        return new SessionPrincipal(session.userId(), session.id(), session.expiration());
    }

    private static DeviceEventQueryDTO parseAndValidatePageBody(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("request body must be a JSON object");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = body.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (!ALLOWED_PAGE_FIELDS.contains(entry.getKey())) {
                throw new IllegalArgumentException("unknown request field");
            }
            if (entry.getValue() == null || entry.getValue().isNull()) {
                throw new IllegalArgumentException("explicit null is not allowed");
            }
        }

        int page = parseIntRange(body.get("page"), DEFAULT_PAGE, 1, MAX_PAGE);
        int size = parseIntRange(body.get("size"), DEFAULT_SIZE, 1, MAX_SIZE);
        String deviceId = parseIdentifier(body.get("deviceId"));
        String channelId = parseIdentifier(body.get("channelId"));
        if (channelId != null && deviceId == null) {
            throw new IllegalArgumentException("channelId requires deviceId");
        }
        String protocol = parseEnum(body.get("protocol"), ALLOWED_PROTOCOLS);
        String eventType = parseExactString(body.get("eventType"), DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE);
        String eventMode = parseEnum(body.get("eventMode"), ALLOWED_MODES);
        String status = parseEnum(body.get("status"), ALLOWED_STATUSES);
        Long from = parseWireMillis(body.get("from"));
        Long to = parseWireMillis(body.get("to"));
        if (from != null && to != null && from >= to) {
            throw new IllegalArgumentException("from must be strictly less than to");
        }

        return new DeviceEventQueryDTO(
            null,
            deviceId,
            channelId,
            protocol,
            eventType,
            eventMode,
            status,
            from,
            to,
            page,
            size
        );
    }

    private static int parseIntRange(JsonNode node, int defaultValue, int min, int max) {
        if (node == null) {
            return defaultValue;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new IllegalArgumentException("integer field type mismatch");
        }
        int value = node.intValue();
        if (value < min || value > max) {
            throw new IllegalArgumentException("integer field out of range");
        }
        return value;
    }

    private static Long parseWireMillis(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new IllegalArgumentException("timestamp field must be an int64");
        }
        long value = node.longValue();
        if (value < MIN_WIRE_MILLIS || value > MAX_WIRE_MILLIS) {
            throw new IllegalArgumentException("timestamp out of range");
        }
        return value;
    }

    private static String parseIdentifier(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException("identifier must be a string");
        }
        String value = node.textValue();
        if (value == null || value.isEmpty() || value.isBlank() || value.length() > MAX_ID_LENGTH
                || containsControlChar(value)) {
            throw new IllegalArgumentException("invalid identifier");
        }
        return value;
    }

    private static String parseEnum(JsonNode node, Set<String> allowed) {
        if (node == null) {
            return null;
        }
        if (!node.isTextual() || !allowed.contains(node.textValue())) {
            throw new IllegalArgumentException("invalid enum value");
        }
        return node.textValue();
    }

    private static String parseExactString(JsonNode node, String expected) {
        if (node == null) {
            return null;
        }
        if (!node.isTextual() || !expected.equals(node.textValue())) {
            throw new IllegalArgumentException("invalid eventType");
        }
        return node.textValue();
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

    private static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static final class UnauthorizedEventSessionException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
