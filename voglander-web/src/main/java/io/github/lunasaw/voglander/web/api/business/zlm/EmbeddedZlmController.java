package io.github.lunasaw.voglander.web.api.business.zlm;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.live.EmbeddedZlmService;
import io.github.lunasaw.voglander.service.live.EmbeddedZlmService.Status;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/business-settings/embedded-zlm")
public class EmbeddedZlmController {
    private final AuthService auth;
    private final EmbeddedZlmService service;

    @EventListener
    public void ready(ApplicationReadyEvent event) {
        if (event.getApplicationContext() instanceof ServletWebServerApplicationContext web && web.getWebServer() != null) {
            service.restore("http://127.0.0.1:" + web.getWebServer().getPort() + web.getServletContext().getContextPath());
        }
    }

    @GetMapping
    public ResponseEntity<AjaxResult<Status>> read(@RequestHeader(value = "Authorization", required = false) String token) {
        if (!VisionController.canManage(auth, token)) return error(403, "仅站点管理员可管理内置 ZLM");
        try {
            return success(service.read());
        } catch (RuntimeException e) {
            return error(503, "内置 ZLM 设置暂不可读");
        }
    }

    @PutMapping
    public ResponseEntity<AjaxResult<Status>> save(@RequestHeader(value = "Authorization", required = false) String token,
            @RequestBody JSONObject request) {
        if (!VisionController.canManage(auth, token)) return error(403, "仅站点管理员可管理内置 ZLM");
        Object version = request.get("expectedVersion");
        if (request.size() != 2 || !(request.get("enabled") instanceof Boolean enabled)
                || !(version instanceof Integer || version instanceof Long)) return invalid();
        long expected = ((Number) version).longValue();
        if (expected < 0 || expected > 9007199254740991L) return invalid();
        try {
            return success(service.save(enabled, expected));
        } catch (EmbeddedZlmService.Conflict e) {
            return error(409, switch (e.getMessage()) {
                case "VERSION" -> "设置已变更，请刷新后重试";
                case "UNSUPPORTED_PLATFORM" -> "当前平台暂不支持内置 ZLM";
                case "MACOS_TOO_OLD" -> "内置 ZLM 需要 macOS 26 或更高版本";
                case "BINARY_MISSING" -> "当前安装包缺少内置 ZLM 程序";
                case "BINARY_INVALID" -> "内置 ZLM 程序校验失败";
                case "ZLM_DISABLED", "HOOK_DISABLED" -> "请先启用 ZLM 接入与 Hook";
                case "PORT_IN_USE" -> "内置 ZLM 端口已被占用";
                default -> "内置 ZLM 尚未完成启停";
            });
        } catch (RuntimeException e) {
            return error(503, "内置 ZLM 设置未能保存");
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<AjaxResult<Status>> invalid() {
        return error(400, "设置需要布尔值和合法版本");
    }

    private static ResponseEntity<AjaxResult<Status>> error(int code, String message) {
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore()).body(AjaxResult.error(code, message));
    }

    private static ResponseEntity<AjaxResult<Status>> success(Status value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(value));
    }
}
