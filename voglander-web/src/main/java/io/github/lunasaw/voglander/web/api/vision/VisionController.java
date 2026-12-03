package io.github.lunasaw.voglander.web.api.vision;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@RestController
@RequestMapping("/api/v1/synthetic-vision")
@ConditionalOnProperty(name = "voglander.vision.enabled", havingValue = "true")
public class VisionController {
    private static final String WORKER = "http://127.0.0.1:18889";
    private final AuthService auth;
    private final VisionEvidence evidence;
    private final io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties image;
    private final HttpClient worker = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public VisionController(AuthService auth, VisionEvidence evidence,
                            io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties image) {
        this.auth = auth;
        this.evidence = evidence;
        this.image = image;
    }

    public static boolean canManage(AuthService auth, String bearer) {
        if (bearer == null || !bearer.startsWith("Bearer ")) return false;
        var user = auth.getUserByToken(bearer.substring(7));
        return user != null && Long.valueOf(1).equals(user.getId()) && Integer.valueOf(1).equals(user.getStatus());
    }

    private void requireAdmin(String bearer) {
        if (!canManage(auth, bearer)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅站点管理员可访问合成分析");
        }
    }

    @GetMapping("/status")
    public AjaxResult<Object> status(@RequestHeader(value = "Authorization", required = false) String bearer) {
        requireAdmin(bearer);
        return json("/status", null);
    }

    @PostMapping("/setting")
    public AjaxResult<Object> setting(@RequestHeader(value = "Authorization", required = false) String bearer,
                               @RequestBody Setting body) {
        requireAdmin(bearer);
        if (body.enabled() == null) return AjaxResult.error(400, "请指定启用状态");
        return json("/setting", Map.of("enabled", body.enabled()));
    }

    @GetMapping("/face")
    public AjaxResult<Object> face(@RequestHeader(value = "Authorization", required = false) String bearer) {
        requireAdmin(bearer);
        return json("/face", null);
    }

    @GetMapping("/face/{id:[a-f0-9]{32}}")
    public AjaxResult<Object> faceRun(@RequestHeader(value = "Authorization", required = false) String bearer,
                                     @PathVariable("id") String id) {
        requireAdmin(bearer);
        return json("/face/" + id, null);
    }

    @PostMapping("/face/prepare")
    public AjaxResult<Object> prepareFace(@RequestHeader(value = "Authorization", required = false) String bearer) {
        requireAdmin(bearer);
        return json("/face/prepare", Map.of());
    }

    @PostMapping("/face/search")
    public AjaxResult<Object> searchFace(@RequestHeader(value = "Authorization", required = false) String bearer,
                                         @RequestBody FaceRequest body) {
        requireAdmin(bearer);
        if (!"amber".equals(body.subject()) && !"navy".equals(body.subject())) {
            return AjaxResult.error(400, "只能检索预登记的合成角色");
        }
        return json("/face/search", Map.of("subject", body.subject()));
    }

    @PostMapping("/face/{id:[a-f0-9]{32}}/live/{camera:north|studio|west|plaza|east}")
    public AjaxResult<Object> faceLive(@RequestHeader(value = "Authorization", required = false) String bearer,
                                      @PathVariable("id") String id, @PathVariable("camera") String camera,
                                      @RequestBody FaceOffer offer) {
        requireAdmin(bearer);
        if (offer.sdp() == null || offer.sdp().length() > 32768 || !offer.sdp().startsWith("v=0")) {
            return AjaxResult.error(400, "视频协商请求无效");
        }
        return json("/face/" + id + "/live/" + camera, Map.of("sdp", offer.sdp()));
    }

    public record FaceOffer(String sdp) {}

    public record FaceRequest(String subject) {}

    @GetMapping("/events")
    public AjaxResult<Object> events(@RequestHeader(value = "Authorization", required = false) String bearer,
                                     @RequestParam(value = "before", defaultValue = "9223372036854775807") long before) {
        requireAdmin(bearer);
        if (before <= 0) return AjaxResult.error(400, "事件游标无效");
        return json("/events?before=" + before, null);
    }

    @GetMapping("/workspace")
    public AjaxResult<Object> workspace(@RequestHeader(value = "Authorization", required = false) String bearer) {
        requireAdmin(bearer);
        var response = json("/workspace", null);
        if (response.getData() instanceof com.alibaba.fastjson2.JSONObject output) {
            output.put("storage", image.getStorage().getProvider());
        }
        return response;
    }

    @PostMapping("/{mode:online|offline}")
    public AjaxResult<Object> search(@RequestHeader(value = "Authorization", required = false) String bearer,
                                     @PathVariable("mode") String mode, @RequestBody Search body) {
        requireAdmin(bearer);
        if (body.role() == null || body.role().length() > 40) return AjaxResult.error(400, "角色无效");
        var value = new java.util.HashMap<String, Object>();
        value.put("role", body.role());
        value.put("begin", body.begin());
        value.put("end", body.end());
        return json("/" + mode, value);
    }

    @GetMapping("/{mode:online|offline}")
    public AjaxResult<Object> searches(@RequestHeader(value = "Authorization", required = false) String bearer,
                                       @PathVariable("mode") String mode) {
        requireAdmin(bearer);
        return json("/" + mode, null);
    }

    @GetMapping("/{mode:online|offline}/{id:[a-f0-9]{32}}")
    public AjaxResult<Object> searchStatus(@RequestHeader(value = "Authorization", required = false) String bearer,
                                           @PathVariable("mode") String mode, @PathVariable("id") String id) {
        requireAdmin(bearer);
        return json("/" + mode + "/" + id, null);
    }

    @GetMapping("/evidence/{id:.+}")
    public ResponseEntity<byte[]> archive(@RequestHeader(value = "Authorization", required = false) String bearer,
                                          @PathVariable("id") String id) throws IOException {
        requireAdmin(bearer);
        return evidence.fetch(id);
    }

    public record Search(String role, Double begin, Double end) {}

    private AjaxResult<Object> json(String path, Map<String, ?> data) {
        var response = call(path, data);
        var payload = JSON.parse(new String(response.body(), StandardCharsets.UTF_8));
        if (response.statusCode() >= 400) {
            var info = (com.alibaba.fastjson2.JSONObject) payload;
            return AjaxResult.error(response.statusCode(), info.getString("message"));
        }
        return AjaxResult.success(payload);
    }

    private HttpResponse<byte[]> call(String path, Map<String, ?> data) {
        var request = HttpRequest.newBuilder(URI.create(WORKER + path)).timeout(Duration.ofSeconds(8));
        if (data != null) request.header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.toJSONString(data)));
        try {
            return worker.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "合成分析请求中断");
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "合成分析服务未就绪");
        }
    }

    public record Setting(Boolean enabled) {}
}
