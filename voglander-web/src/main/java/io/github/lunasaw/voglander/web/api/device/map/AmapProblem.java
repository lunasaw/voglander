package io.github.lunasaw.voglander.web.api.device.map;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

enum AmapProblem {
    ADMIN_REQUIRED(FORBIDDEN, "需要有效的站点管理员身份"),
    AMAP_INPUT_INVALID(BAD_REQUEST, "请检查底图配置格式"),
    AMAP_ROUTE_INPUT_INVALID(BAD_REQUEST, "请检查路线配置格式"),
    AMAP_SECURITY_CODE_UNREADABLE(CONFLICT, "请重新填写安全密钥"),
    SERVER_SECRET_MISSING(CONFLICT, "服务端加密配置不可用"),
    AMAP_SETTINGS_UNREADABLE(SERVICE_UNAVAILABLE, "底图配置存储读取失败"),
    AMAP_ROUTE_SETTINGS_UNREADABLE(SERVICE_UNAVAILABLE, "路线配置存储读取失败"),
    AMAP_SETTINGS_WRITE_FAILED(SERVICE_UNAVAILABLE, "底图配置保存失败"),
    AMAP_ROUTE_WRITE_FAILED(SERVICE_UNAVAILABLE, "路线配置更新失败");

    final HttpStatus status;
    final String message;

    AmapProblem(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    static final class Failure extends ResponseStatusException {
        final AmapProblem problem;

        Failure(AmapProblem problem, HttpStatus status) {
            super(status, problem.message);
            this.problem = problem;
        }
    }
}
