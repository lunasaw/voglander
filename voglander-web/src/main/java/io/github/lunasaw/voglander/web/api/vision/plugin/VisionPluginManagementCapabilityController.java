package io.github.lunasaw.voglander.web.api.vision.plugin;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** Discovery of the management switch, not of worker or media readiness. */
@RestController
public class VisionPluginManagementCapabilityController {
    private final AuthService auth;
    private static final String REGISTRY_LIST = "/api/v1/vision/plugin-versions";
    private final PythonPluginManagementSettings settings;
    private final ObjectProvider<RequestMappingHandlerMapping> webMappings;

    public VisionPluginManagementCapabilityController(AuthService auth,
        PythonPluginManagementSettings settings,
        @Qualifier("requestMappingHandlerMapping") ObjectProvider<RequestMappingHandlerMapping> webMappings) {
        this.auth = auth;
        this.settings = settings;
        this.webMappings = webMappings;
    }

    @GetMapping({"/api/v1/vision/plugin-management/capabilities", "/v1/vision/plugin-management/capabilities"})
    public ResponseEntity<?> capabilities(@RequestHeader(value = "Authorization", required = false) String bearer) {
        if (!VisionController.canManage(auth, bearer)) {
            return ResponseEntity.status(403).cacheControl(CacheControl.noStore())
                .body(AjaxResult.error(403, "仅站点管理员可管理插件版本"));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Capability(enabled(), false));
    }

    private boolean enabled() {
        try { return settings.read().value() && hasRegistryReadHandler(); }
        catch (ResponseStatusException cannotRead) { return false; }
    }

    private boolean hasRegistryReadHandler() {
        var mapping = webMappings.getIfAvailable();
        return mapping != null && mapping.getHandlerMethods().keySet().stream().anyMatch(route ->
            route.getPatternValues().contains(REGISTRY_LIST)
                && route.getMethodsCondition().getMethods().contains(RequestMethod.GET));
    }

    public record Capability(boolean enabled, boolean runtimeAvailable) {}
}
