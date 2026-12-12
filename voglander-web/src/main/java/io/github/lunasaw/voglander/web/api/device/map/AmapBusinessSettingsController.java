package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static org.springframework.http.HttpStatus.FORBIDDEN;

@RestController
@RequestMapping("/business-settings/amap")
public class AmapBusinessSettingsController {
    private final AuthService auth;
    private final AmapBusinessSettings settings;
    private final boolean enabled;

    public AmapBusinessSettingsController(AuthService auth, AmapBusinessSettings settings,
        @Value("${voglander.device-map.enabled:false}") boolean enabled) {
        this.auth = auth;
        this.settings = settings;
        this.enabled = enabled;
    }

    @GetMapping
    public ResponseEntity<AjaxResult<View>> get(@RequestHeader(value = "Authorization", required = false) String token) {
        requireAdmin(token);
        return view(settings.current());
    }

    @PutMapping
    public ResponseEntity<AjaxResult<View>> put(@RequestHeader(value = "Authorization", required = false) String token,
        @RequestBody Update update) {
        requireAdmin(token);
        return view(settings.save(update.webKey(), update.securityCode()));
    }

    @GetMapping("/route")
    public ResponseEntity<AjaxResult<RouteView>> route(@RequestHeader(value = "Authorization", required = false) String token) {
        requireAdmin(token);
        return routeView(!settings.routeServiceKey().isEmpty());
    }

    @PutMapping("/route")
    public ResponseEntity<AjaxResult<RouteView>> putRoute(@RequestHeader(value = "Authorization", required = false) String token,
        @RequestBody RouteUpdate update) {
        requireAdmin(token);
        settings.saveRouteServiceKey(update.webServiceKey());
        return routeView(true);
    }

    @DeleteMapping("/route")
    public ResponseEntity<AjaxResult<RouteView>> deleteRoute(@RequestHeader(value = "Authorization", required = false) String token) {
        requireAdmin(token);
        settings.clearRouteServiceKey();
        return routeView(false);
    }

    private ResponseEntity<AjaxResult<RouteView>> routeView(boolean configured) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(new RouteView(configured)));
    }

    public record RouteView(boolean configured) {}
    public record RouteUpdate(String webServiceKey) {
        @Override public String toString() { return "RouteUpdate[redacted]"; }
    }

    @ExceptionHandler(AmapProblem.Failure.class)
    public ResponseEntity<AjaxResult<Void>> rejected(AmapProblem.Failure error) {
        AjaxResult<Void> body = AjaxResult.error(error.getStatusCode().value(), error.getReason());
        body.put("businessCode", error.problem.name());
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore()).body(body);
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<AjaxResult<Void>> malformed(jakarta.servlet.http.HttpServletRequest request) {
        var problem = request.getRequestURI().endsWith("/route") ? AmapProblem.AMAP_ROUTE_INPUT_INVALID : AmapProblem.AMAP_INPUT_INVALID;
        return rejected(new AmapProblem.Failure(problem, problem.status));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<AjaxResult<Void>> unavailable() {
        return ResponseEntity.internalServerError().cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(500, "服务异常"));
    }

    private void requireAdmin(String token) {
        if (!VisionController.canManage(auth, token)) throw new AmapProblem.Failure(AmapProblem.ADMIN_REQUIRED, FORBIDDEN);
    }

    private ResponseEntity<AjaxResult<View>> view(AmapBusinessSettings.Config c) {
        var view = new View(c.webKey(), !c.securityCode().isBlank(), enabled, enabled && c.ready(),
            c.problem() != null, c.problem() == null ? null : c.problem().name());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(view));
    }

    public record Update(String webKey, String securityCode) {
        @Override public String toString() { return "Update[redacted]"; }
    }
    public record View(String webKey, boolean securityCodeConfigured, boolean mapEnabled, boolean ready,
        boolean securityCodeUnreadable, @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String businessCode) {
        @Override public String toString() { return "View[redacted]"; }
    }
}
