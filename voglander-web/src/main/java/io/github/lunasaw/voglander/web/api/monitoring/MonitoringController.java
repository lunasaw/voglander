package io.github.lunasaw.voglander.web.api.monitoring;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.monitoring.MonitoringMetric;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.monitoring.MonitoringMetricService;
import io.github.lunasaw.voglander.manager.monitoring.MonitoringMetricService.MonitoringNotFoundException;
import io.github.lunasaw.voglander.manager.monitoring.MonitoringMetricService.MonitoringValidationException;
import io.github.lunasaw.voglander.manager.service.AuthService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping(ApiConstant.API_INDEX_V1 + "/monitoring")
public class MonitoringController {
    public static final String REQUIRED_PERMISSION = "Monitoring:View";

    private final AuthService auth;
    private final MonitoringMetricService monitoring;

    public MonitoringController(AuthService auth, MonitoringMetricService monitoring) {
        this.auth = auth;
        this.monitoring = monitoring;
    }

    @GetMapping("/dashboard")
    public ResponseEntity<AjaxResult<MonitoringMetricService.DashboardView>> dashboard(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @RequestParam(required = false) Long from,
        @RequestParam(required = false) Long to,
        @RequestParam(required = false) String range,
        @RequestParam(required = false) String scope,
        @RequestParam(required = false) String deviceId,
        @RequestParam(required = false) String channelId,
        @RequestParam(required = false) String nodeId,
        @RequestParam(required = false) String metricKeys) {
        ResponseEntity<AjaxResult<MonitoringMetricService.DashboardView>> denied = authorize(authorization);
        if (denied != null) return denied;
        try {
            validateWindow(from, to, range);
            validateScope(scope);
            List<String> keys = parseMetricKeys(metricKeys);
            validateMetricKeys(keys);
            MonitoringMetricService.Query query = new MonitoringMetricService.Query(from, to, range, scope,
                deviceId, channelId, nodeId, keys, 1, 200);
            return ok(monitoring.dashboard(query));
        } catch (MonitoringValidationException ex) {
            return badRequest(ex.getMessage(), List.of(Map.of("field", ex.field(), "reason", ex.getMessage())));
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        } catch (MonitoringNotFoundException ex) {
            return error(HttpStatus.NOT_FOUND, ex.getMessage());
        } catch (RuntimeException ex) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "监控指标聚合暂不可用");
        }
    }

    @GetMapping("/metrics/{metricKey}/snapshots")
    public ResponseEntity<AjaxResult<MonitoringMetricService.SnapshotPage>> snapshots(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String metricKey,
        @RequestParam(required = false) Long from,
        @RequestParam(required = false) Long to,
        @RequestParam(required = false) String range,
        @RequestParam(required = false) String scope,
        @RequestParam(required = false) String deviceId,
        @RequestParam(required = false) String channelId,
        @RequestParam(required = false) String nodeId,
        @RequestParam(defaultValue = "1") int page,
        @RequestParam(defaultValue = "200") int size) {
        ResponseEntity<AjaxResult<MonitoringMetricService.SnapshotPage>> denied = authorizeSnapshot(authorization);
        if (denied != null) return denied;
        try {
            validateWindow(from, to, range);
            validateScope(scope);
            if (page < 1 || size < 1 || size > 500) {
                return badRequest("分页参数无效", List.of(Map.of("field", size < 1 || size > 500 ? "size" : "page",
                    "reason", size < 1 || size > 500 ? "必须在 1 到 500 之间" : "必须大于 0")));
            }
            if (MonitoringMetric.fromKey(metricKey) == null) return error(HttpStatus.NOT_FOUND, "指标不存在");
            MonitoringMetricService.Query query = new MonitoringMetricService.Query(from, to, range, scope,
                deviceId, channelId, nodeId, List.of(metricKey), page, size);
            return ok(monitoring.snapshots(metricKey, query));
        } catch (MonitoringValidationException ex) {
            return badRequest(ex.getMessage(), List.of(Map.of("field", ex.field(), "reason", ex.getMessage())));
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        } catch (MonitoringNotFoundException ex) {
            return error(HttpStatus.NOT_FOUND, ex.getMessage());
        } catch (RuntimeException ex) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "监控指标聚合暂不可用");
        }
    }

    private ResponseEntity<AjaxResult<MonitoringMetricService.DashboardView>> authorize(String authorization) {
        String token = bearer(authorization);
        UserDTO user = token == null ? null : auth.getUserByToken(token);
        if (user == null) return error(HttpStatus.UNAUTHORIZED, "请先登录");
        if (user.getPermissions() == null || !user.getPermissions().contains(REQUIRED_PERMISSION)) {
            return error(HttpStatus.FORBIDDEN, "无监控指标查看权限");
        }
        return null;
    }

    private ResponseEntity<AjaxResult<MonitoringMetricService.SnapshotPage>> authorizeSnapshot(String authorization) {
        String token = bearer(authorization);
        UserDTO user = token == null ? null : auth.getUserByToken(token);
        if (user == null) return error(HttpStatus.UNAUTHORIZED, "请先登录");
        if (user.getPermissions() == null || !user.getPermissions().contains(REQUIRED_PERMISSION)) {
            return error(HttpStatus.FORBIDDEN, "无监控指标查看权限");
        }
        return null;
    }

    private static String bearer(String authorization) {
        return authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : null;
    }

    private static void validateWindow(Long from, Long to, String range) {
        if (from != null || to != null) {
            if (from == null || to == null) throw new MonitoringValidationException("from/to", "时间范围参数无效");
            if (range != null) throw new MonitoringValidationException("range", "时间范围参数无效");
            long now = System.currentTimeMillis();
            if (from >= to || to > now + 60_000L || from < now - MonitoringMetric.RETENTION_MS
                || to - from > MonitoringMetric.RETENTION_MS) throw new MonitoringValidationException("from/to", "时间范围参数无效");
        } else if (range != null) {
            MonitoringMetricService.Query.rangeMillis(range);
        }
    }

    private static void validateScope(String scope) {
        if (scope != null && !"SYSTEM".equals(scope)) throw new MonitoringValidationException("scope", "范围参数无效");
    }

    private static List<String> parseMetricKeys(String metricKeys) {
        if (metricKeys == null || metricKeys.isBlank()) return List.of();
        return Arrays.stream(metricKeys.split(",")).map(String::trim).filter(s -> !s.isBlank()).distinct().toList();
    }

    private static void validateMetricKeys(List<String> keys) {
        for (String key : keys) if (MonitoringMetric.fromKey(key) == null) throw new MonitoringNotFoundException("指标不存在");
    }

    private static <T> ResponseEntity<AjaxResult<T>> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }

    private static <T> ResponseEntity<AjaxResult<T>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(AjaxResult.error(status.value(), message));
    }

    private static <T> ResponseEntity<AjaxResult<T>> badRequest(String message) {
        return badRequest(message, List.of());
    }

    private static <T> ResponseEntity<AjaxResult<T>> badRequest(String message, List<Map<String, String>> errors) {
        AjaxResult<T> body = new AjaxResult<>(400, message);
        body.put(AjaxResult.DATA_TAG, Map.of("errors", errors));
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
            .body(body);
    }
}
