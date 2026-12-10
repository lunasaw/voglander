package io.github.lunasaw.voglander.web.api.onvif;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import java.util.ArrayList;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/business-settings/onvif-network")
public class OnvifNetworkSettingsController {
    private final AuthService auth;
    private final OnvifNetworkSettings settings;

    public OnvifNetworkSettingsController(AuthService auth, OnvifNetworkSettings settings) {
        this.auth = auth;
        this.settings = settings;
    }

    @GetMapping
    public ResponseEntity<AjaxResult<OnvifNetworkSettings.Policy>> read(
        @RequestHeader(value = "Authorization", required = false) String token) {
        requireAdmin(token);
        return result(settings.read());
    }

    @PutMapping
    public ResponseEntity<AjaxResult<OnvifNetworkSettings.Policy>> write(
        @RequestHeader(value = "Authorization", required = false) String token, @RequestBody JsonNode body) {
        requireAdmin(token);
        if (!body.isObject() || body.size() != 3 || !body.path("allowedSubnets").isArray()
            || body.path("allowedSubnets").size() > 32 || !body.path("discoveryEnabled").isBoolean()
            || !body.path("expectedVersion").isIntegralNumber() || !body.path("expectedVersion").canConvertToLong()) {
            throw badRequest();
        }
        var ranges = new ArrayList<String>();
        for (JsonNode range : body.path("allowedSubnets")) {
            if (!range.isTextual()) throw badRequest();
            ranges.add(range.textValue());
        }
        return result(settings.save(ranges, body.path("discoveryEnabled").booleanValue(), body.path("expectedVersion").longValue()));
    }

    private void requireAdmin(String token) {
        if (!VisionController.canManage(auth, token)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅站点管理员");
    }

    private static ResponseStatusException badRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "需要网段列表、发现布尔值和合法版本");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> fail(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(exception.getStatusCode().value(), exception.getReason()));
    }

    private static <T> ResponseEntity<AjaxResult<T>> result(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }
}
