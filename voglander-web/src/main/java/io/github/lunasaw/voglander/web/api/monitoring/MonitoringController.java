package io.github.lunasaw.voglander.web.api.monitoring;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.monitoring.MonitoringMetricCatalog;
import io.github.lunasaw.voglander.service.monitoring.MonitoringMetricNotFoundException;
import io.github.lunasaw.voglander.service.monitoring.MonitoringService;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.DataAccessException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/monitoring")
public class MonitoringController {
    private static final long MAX_RANGE_MS = 7L * 24 * 60 * 60 * 1000;
    private final AuthService auth;
    private final MonitoringService monitoring;

    public MonitoringController(AuthService auth, MonitoringService monitoring) {
        this.auth = auth;
        this.monitoring = monitoring;
    }

    @GetMapping("/dashboard")
    public ResponseEntity<AjaxResult<MonitoringService.Dashboard>> dashboard(
        @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
        @RequestParam(required = false) Long from, @RequestParam(required = false) Long to,
        @RequestParam(required = false) String range, @RequestParam(required = false) String scope,
        @RequestParam(required = false) String deviceId, @RequestParam(required = false) String channelId,
        @RequestParam(required = false) String nodeId, @RequestParam(required = false) String metricKeys,
        @RequestParam(required = false, defaultValue = "summary,trends,sources") String include) {
        requireView(authorization);
        MonitoringService.Query query = query(from, to, range, scope, deviceId, channelId, nodeId, metricKeys);
        return ok(monitoring.dashboard(query));
    }

    @GetMapping("/metrics/{metricKey}/snapshots")
    public ResponseEntity<AjaxResult<MonitoringService.SnapshotPage>> snapshots(
        @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
        @PathVariable String metricKey, @RequestParam(required = false) Long from, @RequestParam(required = false) Long to,
        @RequestParam(required = false) String range, @RequestParam(required = false) String scope,
        @RequestParam(required = false) String deviceId, @RequestParam(required = false) String channelId,
        @RequestParam(required = false) String nodeId, @RequestParam(defaultValue = "1") int page,
        @RequestParam(defaultValue = "200") int size) {
        requireView(authorization);
        if (MonitoringMetricCatalog.get(metricKey) == null) {
            throw new MonitoringMetricNotFoundException(metricKey);
        }
        if (page < 1 || size < 1 || size > 500) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数无效");
        MonitoringService.Query query = query(from, to, range, scope, deviceId, channelId, nodeId, List.of(metricKey));
        return ok(monitoring.snapshots(new MonitoringService.SnapshotQuery(metricKey, query, page, size)));
    }

    private MonitoringService.Query query(Long from, Long to, String range, String scope, String deviceId,
                                          String channelId, String nodeId, String metricKeys) {
        List<String> keys = metricKeys == null || metricKeys.isBlank() ? List.of() : Arrays.stream(metricKeys.split(","))
            .map(String::trim).filter(s -> !s.isBlank()).distinct().toList();
        return query(from, to, range, scope, deviceId, channelId, nodeId, keys);
    }

    private MonitoringService.Query query(Long from, Long to, String range, String scope, String deviceId,
                                          String channelId, String nodeId, List<String> keys) {
        long now = System.currentTimeMillis();
        if ((from == null) != (to == null)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "from 和 to 必须同时提供");
        long start;
        long end;
        if (from != null) { start = from; end = to; }
        else {
            long duration = switch (range == null || range.isBlank() ? "24h" : range) {
                case "15m" -> 15 * 60 * 1000L;
                case "1h" -> 60 * 60 * 1000L;
                case "6h" -> 6 * 60 * 60 * 1000L;
                case "24h" -> 24 * 60 * 60 * 1000L;
                case "7d" -> MAX_RANGE_MS;
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "时间范围参数无效");
            };
            start = now - duration; end = now + 1;
        }
        if (start < 0 || end <= start || end - start > MAX_RANGE_MS) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "时间范围参数无效");
        if (scope != null) try { io.github.lunasaw.voglander.common.enums.monitoring.MonitoringScope.valueOf(scope); }
        catch (IllegalArgumentException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "资源范围参数无效"); }
        for (String key : keys) if (MonitoringMetricCatalog.get(key) == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "指标键不受支持");
        return new MonitoringService.Query(start, end, scope, deviceId, channelId, nodeId, keys);
    }

    private void requireView(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() <= 7) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        UserDTO user = auth.getUserByToken(authorization.substring(7));
        if (user == null || user.getId() == null || !Integer.valueOf(1).equals(user.getStatus())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        boolean allowed = user.getPermissions() != null && user.getPermissions().contains("Monitoring:View");
        allowed = allowed || auth.hasActiveRolePermission(user.getId(), "Monitoring:View");
        if (!allowed) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无监控指标查看权限");
    }

    private static <T> ResponseEntity<AjaxResult<T>> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }

    @ExceptionHandler(MonitoringMetricNotFoundException.class)
    public ResponseEntity<AjaxResult<Void>> notFound(MonitoringMetricNotFoundException e) {
        return error(HttpStatus.NOT_FOUND, "指标不存在");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> status(ResponseStatusException e) {
        return error(HttpStatus.valueOf(e.getStatusCode().value()), Objects.requireNonNullElse(e.getReason(), "请求失败"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<AjaxResult<Void>> invalid(IllegalArgumentException e) { return error(HttpStatus.BAD_REQUEST, e.getMessage()); }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<AjaxResult<Void>> unavailable(DataAccessException e) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "监控指标聚合暂不可用");
    }

    private static ResponseEntity<AjaxResult<Void>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(AjaxResult.error(status.value(), message));
    }
}
