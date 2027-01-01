package io.github.lunasaw.voglander.web.interceptor;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.device.DeviceExportController;
import io.github.lunasaw.voglander.web.api.event.controller.DeviceEventController;
import io.github.lunasaw.voglander.web.api.live.controller.RecordingArchiveController;
import io.github.lunasaw.voglander.web.api.live.controller.RecordingArchiveContentController;
import io.github.lunasaw.voglander.web.api.role.RoleController;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;

import java.util.Map;
import java.util.regex.Pattern;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthInterceptor implements HandlerInterceptor {

    private static final Pattern ROLE_OPTIONS_PATH = Pattern.compile("/system/role(?:/list|/[0-9]+)?");
    private static final Pattern PIPELINE_PATH = Pattern.compile("/api/v1/vision/pipeline-(?:tasks|templates)(?:/.*)?");
    private static final Map<String, String> ROLE_WRITE_PERMISSIONS = Map.of(
        "POST", "System:Role:Create",
        "PUT", "System:Role:Edit",
        "DELETE", "System:Role:Delete");

    private final AuthService authService;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) throws Exception {
        String path = req.getServletPath();
        // 仅由 Spring MVC 自动生成 Allow。显式映射的 OPTIONS 仍须鉴权。
        if ("OPTIONS".equals(req.getMethod()) && ROLE_OPTIONS_PATH.matcher(path).matches()
            && handler instanceof HandlerMethod method
            && method.getBeanType().getEnclosingClass() == RequestMappingInfoHandlerMapping.class
            && method.getMethod().getReturnType() == HttpHeaders.class) {
            return true;
        }

        // 以 Spring MVC 匹配的控制器为准，保留角色查询的既有行为。
        boolean role = handler instanceof HandlerMethod method && RoleController.class.isAssignableFrom(method.getBeanType());
        if (role && ("GET".equals(req.getMethod()) || "HEAD".equals(req.getMethod()))) {
            return true;
        }

        // Match the selected handler, never an entire anonymous archive path prefix.
        if (handler instanceof HandlerMethod method && RecordingArchiveContentController.class.isAssignableFrom(method.getBeanType())
            && "file".equals(method.getMethod().getName())) return true;
        boolean archives = handler instanceof HandlerMethod method
            && RecordingArchiveController.class.isAssignableFrom(method.getBeanType());
        boolean onvif = path.equals("/api/v1/onvif") || path.startsWith("/api/v1/onvif/");
        boolean orchestration = path.startsWith("/api/v1/media-orchestration/");
        String header = req.getHeader("Authorization");
        boolean export = handler instanceof HandlerMethod method
            && DeviceExportController.class.isAssignableFrom(method.getBeanType());
        String eventPath = path.isEmpty() ? req.getRequestURI() : path;
        // Use MVC's matched path so a path parameter cannot change the credential policy.
        Object pattern = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String matchedPath = pattern instanceof String route ? route : eventPath;
        boolean pipeline = matchedPath != null && PIPELINE_PATH.matcher(matchedPath).matches();
        boolean pluginFlow = matchedPath != null && matchedPath.startsWith("/api/v1/vision/plugin-flows/");
        boolean capability = "/api/v1/vision/plugin-management/capabilities".equals(matchedPath);
        if (pipeline || pluginFlow || capability) {
            resp.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        boolean events = (handler instanceof HandlerMethod method
            && DeviceEventController.class.isAssignableFrom(method.getBeanType()))
            || (eventPath != null && (eventPath.equals("/api/v1/events") || eventPath.startsWith("/api/v1/events/")));
        String token = role || onvif || orchestration || export || archives || events || pipeline || pluginFlow
            ? (header != null && header.startsWith("Bearer ") ? header.substring(7) : null)
            : extractToken(req);
        io.github.lunasaw.voglander.manager.domaon.dto.UserDTO user;
        try {
            user = token == null ? null : authService.getUserByToken(token);
        } catch (RuntimeException unavailable) {
            if (!pluginFlow) throw unavailable;
            resp.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write(JSON.toJSONString(AjaxResult.error(503, "服务暂不可用")));
            return false;
        }
        JwtUtils.Session eventSession = events && token != null ? JwtUtils.parseSession(token) : null;
        if (user == null || (events && (eventSession == null || user.getId() == null
            || !user.getId().equals(eventSession.userId()) || !Integer.valueOf(1).equals(user.getStatus())))) {
            if (events) {
                resp.setHeader("Cache-Control", "no-store");
            }
            resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write(JSON.toJSONString(AjaxResult.error(401, pluginFlow || capability ? "未登录或登录已过期" : "未登录或 token 已过期")));
            return false;
        }
        String permission = role ? ROLE_WRITE_PERMISSIONS.get(req.getMethod()) : requiredPermission(path);
        boolean permissionDenied = role
            ? permission == null || !authService.hasActiveRolePermission(user.getId(), permission)
            : permission != null
                && (user.getPermissions() == null || !user.getPermissions().contains(permission))
                && !("Monitoring:View".equals(permission)
                    && authService.hasActiveRolePermission(user.getId(), permission));
        boolean eventsDenied = events
            && !authService.hasActiveRolePermission(user.getId(), DeviceEventController.REQUIRED_PERMISSION);
        boolean proxyPlayback = path.startsWith("/api/v1/proxy-playback/");
        boolean onvifDenied = onvif && (user.getId() == null || user.getPermissions() == null
            || !user.getPermissions().contains("Media:Onvif:List")
            || (!"GET".equals(req.getMethod()) && !user.getPermissions().contains("Media:Onvif:Operate")));
        boolean administratorDenied = (orchestration || archives)
            && (!Long.valueOf(1).equals(user.getId()) || !Integer.valueOf(1).equals(user.getStatus()));
        if (administratorDenied || onvifDenied || permissionDenied || eventsDenied
            || (proxyPlayback && (user.getPermissions() == null || !user.getPermissions().contains("Media:StreamProxy:Play")))) {
            if (events) {
                resp.setHeader("Cache-Control", "no-store");
            }
            resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write(JSON.toJSONString(AjaxResult.error(403, "无权限执行此操作")));
            return false;
        }
        if (orchestration) req.setAttribute("orchestrationActor", user.getId().toString());
        if (onvif) req.setAttribute("onvifActor", user.getId().toString());
        if (events) req.setAttribute(DeviceEventController.SESSION_ATTR, eventSession);
        return true;
    }

    private String requiredPermission(String path) {
        if (path.startsWith("/api/v1/monitoring/")) {
            return "Monitoring:View";
        }
        if (path.startsWith("/api/v1/proxy-playback/")) {
            return "Media:StreamProxy:Edit";
        }
        if (path.startsWith("/api/v1/media-node-capabilities/")) {
            return "Media:Node:List";
        }
        if (path.startsWith("/api/v1/live/") || path.startsWith("/api/v1/playback/")
            || path.startsWith("/api/v1/cloud-recordings/")) {
            return "Device:Cmd:Live";
        }
        if (path.equals("/api/v1/ptz/preset")) {
            return "Device:Cmd:Ptz";
        }
        if (path.equals("/api/v1/device-cmd/guard")) {
            return "Device:Cmd:Alarm";
        }
        return null;
    }

    private String extractToken(HttpServletRequest req) {
        String header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) return header.substring(7);
        return req.getParameter("token");
    }
}
