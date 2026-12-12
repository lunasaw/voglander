package io.github.lunasaw.voglander.web.api.vision.plugin;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** The registry switch and installed demo routes are independent of worker health. */
@RestController
public class VisionPluginManagementCapabilityController {
    private final AuthService auth;
    private static final String REGISTRY_LIST = "/api/v1/vision/plugin-versions";
    private static final String DEMO_WORKSPACE = "/api/v1/synthetic-vision/workspace";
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
        final boolean configured;
        try {
            configured = settings.read().value();
        } catch (ResponseStatusException unavailable) {
            return ResponseEntity.status(unavailable.getStatusCode()).cacheControl(CacheControl.noStore())
                .body(AjaxResult.error(unavailable.getStatusCode().value(), "插件管理设置暂不可读"));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new Capability(configured && hasReadHandler(REGISTRY_LIST), false, hasReadHandler(DEMO_WORKSPACE)));
    }

    private boolean hasReadHandler(String path) {
        var mapping = webMappings.getIfAvailable();
        return mapping != null && mapping.getHandlerMethods().keySet().stream().anyMatch(route ->
            route.getPatternValues().contains(path)
                && route.getMethodsCondition().getMethods().contains(RequestMethod.GET));
    }

    public record Capability(boolean enabled, boolean runtimeAvailable, boolean syntheticVisionEnabled) {}
}
