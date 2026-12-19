package io.github.lunasaw.voglander.web.api.iptv;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;

/** Authorize the resolved handler before binding, independently of path spelling or query parameters. */
@Configuration(proxyBeanMethods = false)
@RequiredArgsConstructor
@ConditionalOnProperty(name = "iptv.api.enable", havingValue = "true")
public class IptvAuthorization implements WebMvcConfigurer, HandlerInterceptor {
    private final AuthenticatedUserResolver users;
    private final AuthService auth;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        boolean sync = IptvSyncController.class.isAssignableFrom(method.getBeanType());
        if (!sync && !IptvController.class.isAssignableFrom(method.getBeanType())) {
            return true;
        }
        UserDTO user;
        try {
            user = users.resolveBearer(request.getHeader("Authorization"));
        } catch (ServiceException ex) {
            return reject(response, 401, "未登录或 token 已过期");
        }
        if (!Integer.valueOf(1).equals(user.getStatus()) || (sync && !Long.valueOf(1).equals(user.getId()))
            || !auth.hasActiveRolePermission(user.getId(), sync ? "iptv:sync" : "iptv:view")) {
            return reject(response, 403, "无权限执行此操作");
        }
        return true;
    }

    private boolean reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.toJSONString(AjaxResult.error(status, message)));
        return false;
    }
}
