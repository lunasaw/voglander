package io.github.lunasaw.voglander.web.interceptor;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthInterceptor implements HandlerInterceptor {

    private final AuthService authService;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) throws Exception {
        String path = req.getServletPath();
        boolean onvif = path.equals("/api/v1/onvif") || path.startsWith("/api/v1/onvif/");
        boolean orchestration = path.startsWith("/api/v1/media-orchestration/");
        String header = req.getHeader("Authorization");
        String token = onvif || orchestration
            ? (header != null && header.startsWith("Bearer ") ? header.substring(7) : null)
            : extractToken(req);
        var user = token == null ? null : authService.getUserByToken(token);
        if (user == null) {
            resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write(JSON.toJSONString(AjaxResult.error(401, "未登录或 token 已过期")));
            return false;
        }
        String permission = requiredPermission(path);
        boolean proxyPlayback = path.startsWith("/api/v1/proxy-playback/");
        boolean onvifDenied = onvif && (user.getId() == null || user.getPermissions() == null
            || !user.getPermissions().contains("Media:Onvif:List")
            || (!"GET".equals(req.getMethod()) && !user.getPermissions().contains("Media:Onvif:Operate")));
        boolean orchestrationDenied = orchestration && (!Long.valueOf(1).equals(user.getId()) || !Integer.valueOf(1).equals(user.getStatus()));
        if (orchestrationDenied || onvifDenied || (permission != null && (user.getPermissions() == null || !user.getPermissions().contains(permission)))
            || (proxyPlayback && (user.getPermissions() == null || !user.getPermissions().contains("Media:StreamProxy:Play")))) {
            resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write(JSON.toJSONString(AjaxResult.error(403, "无权限执行此操作")));
            return false;
        }
        if (orchestration) req.setAttribute("orchestrationActor", user.getId().toString());
        if (onvif) req.setAttribute("onvifActor", user.getId().toString());
        return true;
    }

    private String requiredPermission(String path) {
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
