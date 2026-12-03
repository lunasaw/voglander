package io.github.lunasaw.voglander.web.api.vision;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.service.AuthService;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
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
    private final HttpClient worker = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public VisionController(AuthService auth) {
        this.auth = auth;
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

    @GetMapping("/results")
    public AjaxResult<Object> results(@RequestHeader(value = "Authorization", required = false) String bearer,
                               @RequestParam("q") String q) {
        requireAdmin(bearer);
        if (q.length() > 40) return AjaxResult.error(400, "检索词过长");
        return json("/results?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8), null);
    }

    @PostMapping("/setting")
    public AjaxResult<Object> setting(@RequestHeader(value = "Authorization", required = false) String bearer,
                               @RequestBody Setting body) {
        requireAdmin(bearer);
        if (body.enabled() == null) return AjaxResult.error(400, "请指定启用状态");
        return json("/setting", Map.of("enabled", body.enabled()));
    }

    @PostMapping("/run")
    public AjaxResult<Object> start(@RequestHeader(value = "Authorization", required = false) String bearer,
                             @RequestBody Start body) {
        requireAdmin(bearer);
        if (body.source() == null || !body.source().matches("north|studio|south")) {
            return AjaxResult.error(400, "仅支持内置合成源");
        }
        return json("/run", Map.of("source", body.source()));
    }

    @GetMapping(value = "/media/{id}", produces = "video/mp4")
    public ResponseEntity<byte[]> media(@RequestHeader(value = "Authorization", required = false) String bearer,
                                 @PathVariable("id") String id) {
        requireAdmin(bearer);
        if (!id.matches("[a-f0-9]{32}")) return ResponseEntity.notFound().build();
        var response = call("/media/" + id, null);
        if (response.statusCode() == 404) return ResponseEntity.notFound().build();
        if (response.statusCode() != 200) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        return ResponseEntity.ok().contentType(MediaType.valueOf("video/mp4"))
            .cacheControl(CacheControl.noStore()).body(response.body());
    }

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
    public record Start(String source) {}
}
