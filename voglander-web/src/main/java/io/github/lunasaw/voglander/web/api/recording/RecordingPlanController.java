package io.github.lunasaw.voglander.web.api.recording;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Plan;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Source;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Window;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.recording.RecordingPlans;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/recording-plans")
@ConditionalOnProperty(name = {"voglander.recording-plans.enabled", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class RecordingPlanController {
    private final AuthService auth;
    private final RecordingPlans plans;

    public record Detail(long id, long revision, String protocol, String deviceId, String channelId,
                         String zoneId, List<Integer> days, String start, String end, boolean enabled, String state) {}

    @GetMapping
    public ResponseEntity<AjaxResult<List<Detail>>> list(HttpServletRequest request,
        @RequestParam(defaultValue = "0") long afterId, @RequestParam(defaultValue = "50") int limit) {
        return authorized(request, () -> plans.list(afterId, limit).stream().map(this::view).toList());
    }

    @GetMapping("/{id}")
    public ResponseEntity<AjaxResult<Detail>> detail(HttpServletRequest request, @PathVariable long id) {
        return authorized(request, () -> view(plans.detail(id)));
    }

    @PostMapping
    public ResponseEntity<AjaxResult<Detail>> create(HttpServletRequest request, @RequestBody JsonNode input) {
        return authorized(request, () -> {
            require(input.size() == 7);
            Source source = new Source(text(input, "protocol"), text(input, "deviceId"), text(input, "channelId"));
            return view(plans.create(source, window(input, true)));
        });
    }

    @PutMapping("/{id}")
    public ResponseEntity<AjaxResult<Detail>> edit(HttpServletRequest request, @PathVariable long id,
            @RequestBody JsonNode input) {
        return authorized(request, () -> {
            require(input.size() == 6 && input.path("enabled").isBoolean());
            return view(plans.update(id, revision(input), window(input, input.get("enabled").booleanValue())));
        });
    }

    @PostMapping("/{id}/disable")
    public ResponseEntity<AjaxResult<Detail>> disable(HttpServletRequest request, @PathVariable long id,
            @RequestBody JsonNode input) {
        return authorized(request, () -> {
            require(input.size() == 1);
            return view(plans.update(id, revision(input), null));
        });
    }

    private static long revision(JsonNode input) {
        var version = input.path("revision");
        require(version.isIntegralNumber() && version.canConvertToLong() && version.longValue() > 0);
        return version.longValue();
    }

    private static String text(JsonNode input, String name) {
        require(input.path(name).isTextual());
        return input.get(name).textValue();
    }

    private static Window window(JsonNode input, boolean enabled) {
        var values = input.path("days");
        require(values.isArray() && values.size() <= 7);
        List<Integer> days = new ArrayList<>();
        for (var day : values) {
            require(day.isIntegralNumber() && day.canConvertToInt());
            days.add(day.intValue());
        }
        return new Window(text(input, "zoneId"), days, text(input, "start"), text(input, "end"), enabled);
    }

    private Detail view(Plan row) {
        var window = row.window();
        return new Detail(row.id(), row.revision(), row.source().protocol(), row.source().deviceId(),
            row.source().channelId(), window.zoneId(), window.days(), window.start(), window.end(), window.enabled(), row.state());
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }

    private <T> ResponseEntity<AjaxResult<T>> authorized(HttpServletRequest request, Supplier<T> operation) {
        try {
            String header = request.getHeader("Authorization");
            var actor = header == null || !header.startsWith("Bearer ") ? null : auth.getUserByToken(header.substring(7));
            if (actor == null) return rejected(401, "未登录或 token 已过期");
            if (!Long.valueOf(1).equals(actor.getId()) || !Integer.valueOf(1).equals(actor.getStatus())) {
                throw new RecordingPlans.Denied();
            }
            plans.authorize(null);
            return ResponseEntity.ok(AjaxResult.success(operation.get()));
        } catch (RecordingPlans.Denied forbidden) {
            return rejected(403, "无权限执行此操作");
        } catch (RecordingPlans.Missing missing) {
            return rejected(404, "录像计划或来源不存在");
        } catch (RecordingPlanManager.Conflict | DuplicateKeyException conflict) {
            return rejected(409, "录像计划冲突");
        } catch (IllegalArgumentException invalid) {
            return rejected(400, "录像计划参数无效");
        } catch (RuntimeException unavailable) {
            return rejected(503, "录像计划暂不可用");
        }
    }

    private static <T> ResponseEntity<AjaxResult<T>> rejected(int status, String message) {
        return ResponseEntity.status(status).body(AjaxResult.error(status, message));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<AjaxResult<Void>> invalid() {
        return rejected(400, "录像计划参数无效");
    }
}
