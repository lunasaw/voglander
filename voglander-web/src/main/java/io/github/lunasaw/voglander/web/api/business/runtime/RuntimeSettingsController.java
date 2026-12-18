package io.github.lunasaw.voglander.web.api.business.runtime;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.web.config.ProtocolLabRuntimeSettings;
import java.time.Instant;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/business-settings/runtime")
public class RuntimeSettingsController {
    private final ProtocolLabRuntimeSettings protocol;
    private final PythonPluginManagementSettings plugins;

    public RuntimeSettingsController(ProtocolLabRuntimeSettings protocol, PythonPluginManagementSettings plugins) {
        this.protocol = protocol;
        this.plugins = plugins;
    }

    public record Item(String key, String type, boolean value, long version, String source, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant updatedAt) {}
    public record Items(List<Item> items) {}

    @GetMapping
    public ResponseEntity<AjaxResult<Items>> list(@RequestHeader(value="Authorization", required=false) String token) {
        return result(new Items(List.of(protocol.readRuntime(token), plugins.read())));
    }

    @PutMapping("/{key}")
    public ResponseEntity<AjaxResult<Item>> write(@RequestHeader(value="Authorization", required=false) String token,
        @PathVariable("key") String key, @RequestBody JsonNode request) {
        // Authenticate before disclosing definitions or validation details.
        protocol.requireAdmin(token);
        boolean pluginKey = RuntimeSettingsManager.Definition.PYTHON_PLUGIN_MANAGEMENT_ENABLED.id().equals(key);
        if (!pluginKey && !RuntimeSettingsManager.Definition.PROTOCOL_LAB_ENABLED.id().equals(key)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知运行设置");
        }
        if (!request.isObject() || request.size() != 2 || !request.path("value").isBoolean()
            || !request.path("expectedVersion").isIntegralNumber() || !request.path("expectedVersion").canConvertToLong()
            || request.path("expectedVersion").longValue() < 0 || request.path("expectedVersion").longValue() == Long.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设置需要布尔值和合法版本");
        }
        boolean value = request.path("value").booleanValue();
        long version = request.path("expectedVersion").longValue();
        return result(pluginKey ? plugins.update(value, version) : protocol.updateRuntime(token, value, version));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> fail(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(e.getStatusCode().value(), e.getReason()));
    }

    private static <T> ResponseEntity<AjaxResult<T>> result(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }
}
