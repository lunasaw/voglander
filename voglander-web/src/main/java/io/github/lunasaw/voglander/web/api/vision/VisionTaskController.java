package io.github.lunasaw.voglander.web.api.vision;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson2.JSONObject;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.vision.VisionTaskApplicationService;
import io.github.lunasaw.voglander.service.vision.VisionTaskCommands;

@RestController
@RequestMapping("/api/v1/synthetic-vision/tasks")
@ConditionalOnProperty(prefix = "voglander.vision", name = {"enabled", "fixture-tasks-enabled"}, havingValue = "true")
public class VisionTaskController {
    private final AuthService auth;
    private final VisionTaskApplicationService tasks;

    public VisionTaskController(AuthService auth, VisionTaskApplicationService tasks) {
        this.auth = auth;
        this.tasks = tasks;
    }

    private String owner(String bearer) {
        if (!VisionController.canManage(auth, bearer)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅站点管理员可运行合成分析");
        }
        // Existing synthetic analysis is intentionally limited to the active built-in administrator.
        return "1";
    }

    @GetMapping("/onvif-person/state")
    public AjaxResult<Map<String, Boolean>> onvifState(
        @RequestHeader(value = "Authorization", required = false) String bearer) {
        owner(bearer);
        return AjaxResult.success(Map.of("enabled", tasks.supportsOnvif()));
    }

    @GetMapping("/channels")
    public AjaxResult<List<JSONObject>> channels(@RequestHeader(value = "Authorization", required = false) String bearer) {
        owner(bearer);
        return AjaxResult.success(tasks.channels());
    }

    @PostMapping("/fixture")
    public AjaxResult<JSONObject> provision(@RequestHeader(value = "Authorization", required = false) String bearer) {
        owner(bearer);
        try {
            return AjaxResult.success(tasks.provision());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "合成演练源请求中断");
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "合成演练源未就绪");
        }
    }

    @PostMapping
    public AjaxResult<Map<String, String>> create(@RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestHeader("Idempotency-Key") String key, @RequestBody VisionTaskCommands.Request request) {
        String actor = owner(bearer);
        if (request != null && request.onvifDeviceId() != null && !tasks.supportsOnvif()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "尚未启用 ONVIF 人形检测");
        }
        return AjaxResult.success(Map.of("id", tasks.create(actor, key, request)));
    }

    @GetMapping
    public AjaxResult<VisionTaskApplicationService.Page> list(@RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestParam(name = "page", defaultValue = "1") int page, @RequestParam(name = "size", defaultValue = "20") int size) {
        return AjaxResult.success(tasks.list(owner(bearer), page, size));
    }

    @GetMapping("/{id}")
    public AjaxResult<VisionTaskApplicationService.Summary> detail(
        @RequestHeader(value = "Authorization", required = false) String bearer, @PathVariable("id") String id) {
        return AjaxResult.success(tasks.detail(owner(bearer), id));
    }

    @PostMapping("/{id}/stop")
    public AjaxResult<VisionTaskApplicationService.Summary> stop(
        @RequestHeader(value = "Authorization", required = false) String bearer, @PathVariable("id") String id) {
        return AjaxResult.success(tasks.stop(owner(bearer), id));
    }

    @GetMapping("/{id}/batch/{execution}")
    public AjaxResult<JSONObject> batch(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("id") String id, @PathVariable("execution") String execution) {
        return AjaxResult.success(tasks.batch(owner(bearer), id, execution));
    }

    public record PreviewOffer(String sdp) {}

    @PostMapping("/{id}/events/{event:[a-f0-9]{64}}/preview")
    public AjaxResult<JSONObject> preview(
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("id") String id, @PathVariable("event") String event, @RequestBody PreviewOffer offer) {
        String user = owner(bearer);
        if (offer.sdp() == null || offer.sdp().length() > 32768 || !offer.sdp().startsWith("v=0")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "直播协商参数无效");
        }
        try {
            return AjaxResult.success(tasks.preview(user, id, event, offer.sdp()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "机位直播已中断");
        } catch (IOException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "机位直播暂不可用");
        }
    }

    @GetMapping("/{id}/rounds")
    public AjaxResult<List<JSONObject>> rounds(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("id") String id, @RequestParam(name = "size", defaultValue = "100") int size) {
        String user = owner(bearer);
        if (size < 1 || size > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "轮次分页无效");
        return AjaxResult.success(tasks.rounds(user, id, size));
    }

    @GetMapping("/{id}/event-page")
    public AjaxResult<VisionTaskApplicationService.EventPage> eventPage(
        @RequestHeader(value = "Authorization", required = false) String bearer, @PathVariable("id") String id,
        @RequestParam(name = "before", required = false) String before,
        @RequestParam(name = "size", defaultValue = "100") int size) {
        String user = owner(bearer);
        if (size < 1 || size > 200 || (before != null && !before.matches("[a-f0-9]{64}"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "事件分页无效");
        }
        return AjaxResult.success(tasks.eventPage(user, id, before, size));
    }

    @GetMapping("/{id}/events")
    public AjaxResult<List<JSONObject>> events(@RequestHeader(value = "Authorization", required = false) String bearer,
        @PathVariable("id") String id, @RequestParam(name = "offset", defaultValue = "0") long offset,
        @RequestParam(name = "size", defaultValue = "100") int size) {
        String user = owner(bearer);
        if (offset < 0 || size < 1 || size > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "事件分页无效");
        return AjaxResult.success(tasks.events(user, id, offset, size));
    }
}
