package io.github.lunasaw.voglander.web.api.business.sip;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/business-settings/gb28181-sip")
public class SipBusinessSettingsController {
    private final AuthService auth;
    private final SipBusinessSettings settings;

    public SipBusinessSettingsController(AuthService auth, SipBusinessSettings settings) {
        this.auth = auth;
        this.settings = settings;
    }

    public record RevealedPassword(@JsonProperty String password) {
        @Override public String toString() { return "RevealedPassword[redacted]"; }
    }

    @GetMapping
    public ResponseEntity<AjaxResult<SipBusinessSettings.Metadata>> read(
        @RequestHeader(name="Authorization", required=false) String bearer) {
        requireAdmin(bearer);
        return result(settings.read());
    }

    @GetMapping("/password")
    public ResponseEntity<AjaxResult<RevealedPassword>> reveal(
        @RequestHeader(name="Authorization", required=false) String bearer) {
        requireAdmin(bearer);
        return result(new RevealedPassword(settings.reveal()));
    }

    @PutMapping
    public ResponseEntity<AjaxResult<SipBusinessSettings.Metadata>> write(
        @RequestHeader(name="Authorization", required=false) String bearer,
        @RequestBody SipBusinessSettings.Update body) {
        requireAdmin(bearer);
        return result(settings.write(body));
    }

    private void requireAdmin(String bearer) {
        if (!VisionController.canManage(auth, bearer)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅站点管理员");
        }
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<AjaxResult<Void>> malformed() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(400, "SIP 设置格式无效"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> fail(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(exception.getStatusCode().value(), exception.getReason()));
    }

    private static <V> ResponseEntity<AjaxResult<V>> result(V value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }
}
