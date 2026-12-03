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
        String token = extractToken(req);
        var user = token == null ? null : authService.getUserByToken(token);
        if (user == null) {
            resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write(JSON.toJSONString(AjaxResult.error(401, "未登录或 token 已过期")));
            return false;
        }
        String path = req.getServletPath();
        if ((path.startsWith("/api/v1/live/") || path.startsWith("/api/v1/playback/") || path.startsWith("/api/v1/cloud-recordings/"))
            && (user.getPermissions() == null || !user.getPermissions().contains("Device:Cmd:Live"))) {
            resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write(JSON.toJSONString(AjaxResult.error(403, "无设备点播权限")));
            return false;
        }
        return true;
    }

    private String extractToken(HttpServletRequest req) {
        String header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) return header.substring(7);
        return req.getParameter("token");
    }
}
