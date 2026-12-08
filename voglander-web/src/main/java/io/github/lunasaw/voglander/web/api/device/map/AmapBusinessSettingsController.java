package io.github.lunasaw.voglander.web.api.device.map;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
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
        return view();
    }

    @PutMapping
    public ResponseEntity<AjaxResult<View>> put(@RequestHeader(value = "Authorization", required = false) String token,
        @RequestBody Update update) {
        requireAdmin(token);
        settings.save(update.webKey(), update.securityCode());
        return view();
    }

    @GetMapping("/route")
    public ResponseEntity<AjaxResult<RouteView>> route(@RequestHeader(value = "Authorization", required = false) String token) {
        requireAdmin(token);
        return routeView();
    }

    @PutMapping("/route")
    public ResponseEntity<AjaxResult<RouteView>> putRoute(@RequestHeader(value = "Authorization", required = false) String token,
        @RequestBody RouteUpdate update) {
        requireAdmin(token);
        settings.saveRouteServiceKey(update.webServiceKey());
        return routeView();
    }

    @DeleteMapping("/route")
    public ResponseEntity<AjaxResult<RouteView>> deleteRoute(@RequestHeader(value = "Authorization", required = false) String token) {
        requireAdmin(token);
        settings.clearRouteServiceKey();
        return routeView();
    }

    private ResponseEntity<AjaxResult<RouteView>> routeView() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(AjaxResult.success(new RouteView(!settings.routeServiceKey().isEmpty())));
    }

    public record RouteView(boolean configured) {}
    public record RouteUpdate(String webServiceKey) {
        @Override public String toString() { return "RouteUpdate[redacted]"; }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    private void requireAdmin(String token) {
        if (!VisionController.canManage(auth, token)) throw new ResponseStatusException(FORBIDDEN);
    }

    private ResponseEntity<AjaxResult<View>> view() {
        var c = settings.current();
        var view = new View(c.webKey(), !c.securityCode().isBlank(), enabled, enabled && c.ready());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(view));
    }

    public record Update(String webKey, String securityCode) {}
    public record View(String webKey, boolean securityCodeConfigured, boolean mapEnabled, boolean ready) {}
}
