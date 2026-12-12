package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Platform recorder, not ONVIF Device Recording/Replay. The archive resides on the local product media node. */
@RestController
@RequestMapping("/api/v1/onvif/devices/{id}/cloud-recording")
public class OnvifCloudRecordingController {
    private static final String ARCHIVE_NODE = "zlm-product";
    private final OnvifRegistry registry;
    private final OnvifNetwork network;
    private final OnvifSoap soap;
    private final ObjectProvider<CloudRecordingService> provider;

    OnvifCloudRecordingController(OnvifRegistry registry, OnvifNetwork network, OnvifSoap soap,
        ObjectProvider<CloudRecordingService> provider) {
        this.registry = registry;
        this.network = network;
        this.soap = soap;
        this.provider = provider;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    @GetMapping
    public AjaxResult<State> state(@PathVariable String id, @RequestParam(required = false) String profile) {
        var camera = registry.get(id);
        var archive = provider.getIfAvailable();
        if (archive == null) return AjaxResult.success(new State(false, false, "站点未启用云端录像"));
        if (!ARCHIVE_NODE.equals(camera.node())) return AjaxResult.success(new State(false, false, "云端录像仅支持本地归档媒体节点"));
        if (profile == null || profile.isBlank()) return AjaxResult.success(new State(true, false, "请选择码流"));
        return AjaxResult.success(new State(true, archive(() -> archive.onvifIsRecording(stream(camera, profile))), ""));
    }

    @PostMapping("/start")
    public AjaxResult<State> start(@PathVariable String id, @RequestBody StartRequest request) {
        var camera = registry.get(id);
        var archive = available(camera);
        String stream = stream(camera, request.profile());
        archive(() -> {
            if (!archive.onvifIsRecording(stream)) {
                var rtsp = soap.stream(network.device(camera.address()), request.profile(), request.credentials());
                archive.startOnvif(stream, OnvifMedia.playbackUrl(rtsp, request.credentials()));
            }
            return null;
        });
        return AjaxResult.success(new State(true, true, ""));
    }

    @PostMapping("/stop")
    public AjaxResult<State> stop(@PathVariable String id, @RequestBody ProfileRequest request) {
        var camera = registry.get(id);
        var archive = available(camera);
        String stream = stream(camera, request.profile());
        archive(() -> { archive.stopOnvif(stream); return null; });
        return AjaxResult.success(new State(true, false, ""));
    }

    @GetMapping("/clips")
    public AjaxResult<List<CloudRecordingService.Clip>> clips(@PathVariable String id, @RequestParam String profile,
        @RequestParam long from, @RequestParam long to) {
        var camera = registry.get(id);
        var archive = available(camera);
        String stream = stream(camera, profile);
        try {
            return AjaxResult.success(archive(() -> archive.listOnvif(stream, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择不超过 7 天的有效时间段");
        }
    }

    @GetMapping("/timeline")
    public AjaxResult<CloudRecordingService.Timeline> timeline(@PathVariable String id, @RequestParam String profile,
        @RequestParam long from, @RequestParam long to) {
        var camera = registry.get(id);
        var archive = available(camera);
        String stream = stream(camera, profile);
        try {
            return AjaxResult.success(archive(() -> archive.timelineOnvif(stream, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择不超过 7 天的有效时间段");
        }
    }

    @PostMapping("/grant")
    public ResponseEntity<AjaxResult<Map<String, String>>> grant(@PathVariable String id, @RequestBody GrantRequest request) {
        var camera = registry.get(id);
        var archive = available(camera);
        String stream = stream(camera, request.profile());
        try {
            String ticket = archive(() -> archive.grantOnvif(stream, request.key()));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(Map.of("ticket", ticket)));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "录像不存在或不属于该设备码流");
        }
    }

    private CloudRecordingService available(OnvifRegistry.Camera camera) {
        var archive = provider.getIfAvailable();
        if (archive == null || !ARCHIVE_NODE.equals(camera.node())) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "该设备未配置云端录像归档");
        }
        return archive;
    }

    static String stream(OnvifRegistry.Camera camera, String profile) {
        if (profile == null || profile.isBlank() || profile.length() > 256 || profile.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有效的 ONVIF 码流");
        }
        try {
            var identity = camera.node() + "\n" + camera.id() + "\n" + profile;
            return "onvif_cloud_" + HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)), 0, 16);
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static <T> T archive(ArchiveAction<T> operation) {
        try { return operation.run(); }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "录像操作中断，请稍后刷新状态");
        } catch (IOException | com.alibaba.fastjson2.JSONException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "云端录像服务未能完成请求");
        }
    }

    private interface ArchiveAction<T> { T run() throws IOException, InterruptedException; }
    record State(boolean available, boolean recording, String reason) {}
    record ProfileRequest(String profile) {}
    record StartRequest(String profile, OnvifSoap.Credentials credentials) {}
    record GrantRequest(String profile, String key) {}
}
