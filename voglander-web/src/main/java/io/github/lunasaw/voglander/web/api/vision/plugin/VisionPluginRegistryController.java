package io.github.lunasaw.voglander.web.api.vision.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import org.springframework.context.annotation.Lazy;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping({"/api/v1/vision/plugin-versions","/v1/vision/plugin-versions"})
public class VisionPluginRegistryController {
    private final AuthService auth;
    private final VisionPluginRegistry registry;

    private final PythonPluginManagementSettings settings;

    public VisionPluginRegistryController(AuthService auth,@Lazy VisionPluginRegistry registry,
        PythonPluginManagementSettings settings) {
        this.auth=auth;
        this.registry=registry;
        this.settings=settings;
    }

    @GetMapping
    public ResponseEntity<AjaxResult<List<VisionPluginRegistry.Item>>> list(@RequestHeader(value="Authorization", required=false) String token) {
        requireAdmin(token);
        return settings.whileEnabled(() -> result(registry.list()));
    }

    @GetMapping("/{pluginId}/{version}")
    public ResponseEntity<AjaxResult<VisionPluginRegistry.Item>> read(@RequestHeader(value="Authorization", required=false) String token,
        @PathVariable("pluginId") String pluginId,@PathVariable("version") String version) {
        requireAdmin(token);
        return settings.whileEnabled(() -> result(registry.read(pluginId,version)));
    }

    @PostMapping
    public ResponseEntity<AjaxResult<VisionPluginRegistry.Item>> register(@RequestHeader(value="Authorization", required=false) String token,
        @RequestHeader(value="Idempotency-Key",required=false) String key,@RequestBody JsonNode body) {
        requireAdmin(token);
        return settings.whileEnabled(() -> {
            if (!body.isObject() || body.size()!=2 || !body.path("uploadRef").isTextual() || !body.path("zipSha256").isTextual()) throw invalid();
            return result(registry.register(key,body.path("uploadRef").textValue(),body.path("zipSha256").textValue()));
        });
    }

    @PostMapping("/{pluginId}/{version}/{action:approve|publish|revoke}")
    public ResponseEntity<AjaxResult<VisionPluginRegistry.Item>> update(@RequestHeader(value="Authorization", required=false) String token,
        @PathVariable("pluginId") String pluginId,@PathVariable("version") String version,@PathVariable("action") String action,
        @RequestBody JsonNode body) {
        requireAdmin(token);
        return settings.whileEnabled(() -> {
            if (!body.isObject() || body.size()!=1 || !body.path("expectedRevision").isIntegralNumber()
                || !body.path("expectedRevision").canConvertToLong()) throw invalid();
            long expected=body.path("expectedRevision").longValue();
            return result(switch (action) {
                case "approve" -> registry.approve(pluginId,version,expected);
                case "publish" -> registry.publish(pluginId,version,expected);
                case "revoke" -> registry.revoke(pluginId,version,expected);
                default -> throw invalid();
            });
        });
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> fail(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(exception.getStatusCode().value(),exception.getReason()));
    }

    private void requireAdmin(String bearer) {
        if (!VisionController.canManage(auth,bearer)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"仅站点管理员可管理插件版本");
    }
    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,"请求参数不合法");
    }
    private static <T> ResponseEntity<AjaxResult<T>> result(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }
}
