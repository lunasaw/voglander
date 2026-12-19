package io.github.lunasaw.voglander.web.api.live.controller;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.RecordingStorageManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.live.RecordingStorage;
import io.github.lunasaw.voglander.service.live.RecordingStorage.Capacity;
import io.github.lunasaw.voglander.service.live.RecordingStorage.Cleanup;
import io.github.lunasaw.voglander.service.live.RecordingStorage.Preview;
import io.github.lunasaw.voglander.service.live.RecordingStorage.Retention;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.NoSuchElementException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/recording-storage/{nodeId}")
@ConditionalOnProperty(name = {"voglander.recording-archives.enabled", "voglander.recording-storage.enabled"}, havingValue = "true")
public class RecordingStorageController {
    private final AuthService auth;
    private final RecordingStorage storage;

    @GetMapping("/capacity")
    public ResponseEntity<AjaxResult<Capacity>> capacity(HttpServletRequest request, @PathVariable String nodeId) {
        return authorized(request, nodeId, () -> storage.capacity(nodeId));
    }

    @GetMapping("/policy")
    public ResponseEntity<AjaxResult<Retention>> policy(HttpServletRequest request, @PathVariable String nodeId) {
        return authorized(request, nodeId, () -> storage.policy(nodeId));
    }

    @PutMapping("/policy")
    public ResponseEntity<AjaxResult<Retention>> save(HttpServletRequest request, @PathVariable String nodeId,
                                                     @RequestBody JsonNode input) {
        return authorized(request, nodeId, () -> {
            var revision = input.path("revision");
            var days = input.path("retentionDays");
            var enabled = input.path("enabled");
            if (input.size() != 3 || !revision.isIntegralNumber() || !revision.canConvertToLong()
                || !days.isIntegralNumber() || !days.canConvertToInt() || !enabled.isBoolean()) {
                throw new IllegalArgumentException();
            }
            return storage.save(nodeId, revision.longValue(), days.intValue(), enabled.booleanValue());
        });
    }

    @GetMapping("/preview")
    public ResponseEntity<AjaxResult<Preview>> preview(HttpServletRequest request, @PathVariable String nodeId) {
        return authorized(request, nodeId, () -> storage.preview(nodeId));
    }

    @GetMapping("/cleanup")
    public ResponseEntity<AjaxResult<Cleanup>> cleanup(HttpServletRequest request, @PathVariable String nodeId) {
        return authorized(request, nodeId, () -> storage.cleanup(nodeId));
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run() throws IOException;
    }

    private <T> ResponseEntity<AjaxResult<T>> authorized(HttpServletRequest request, String node, Operation<T> action) {
        try {
            String header = request.getHeader("Authorization");
            var actor = header == null || !header.startsWith("Bearer ") ? null : auth.getUserByToken(header.substring(7));
            if (actor == null) return rejected(401, "未登录或 token 已过期");
            if (!Long.valueOf(1L).equals(actor.getId()) || !Integer.valueOf(1).equals(actor.getStatus())) {
                throw new SecurityException();
            }
            storage.authorize();
            if (node.isBlank() || node.length() > 128 || node.codePoints().anyMatch(Character::isISOControl)
                || !request.getParameterMap().isEmpty()) throw new IllegalArgumentException();
            return ResponseEntity.ok(AjaxResult.success(action.run()));
        } catch (SecurityException denied) {
            return rejected(403, "无权限执行此操作");
        } catch (NoSuchElementException missing) {
            return rejected(404, "录像存储节点不存在");
        } catch (RecordingStorageManager.Conflict conflict) {
            return rejected(409, "录像存储策略冲突");
        } catch (IllegalArgumentException invalid) {
            return rejected(400, "录像存储参数无效");
        } catch (IOException | RuntimeException unavailable) {
            return rejected(503, "录像存储暂不可用");
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<AjaxResult<Void>> invalid() {
        return rejected(400, "录像存储参数无效");
    }

    private static <T> ResponseEntity<AjaxResult<T>> rejected(int status, String message) {
        return ResponseEntity.status(status).body(AjaxResult.error(status, message));
    }
}
