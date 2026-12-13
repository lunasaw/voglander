package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/onvif/lab/cloud-recording")
class OnvifLabCloudRecordingController {
    private final OnvifLab lab;
    private final OnvifLabCloudRecorder recorder;

    OnvifLabCloudRecordingController(OnvifLab lab, OnvifLabCloudRecorder recorder) {
        this.lab = lab;
        this.recorder = recorder;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    @GetMapping
    public AjaxResult<State> state(@RequestAttribute("onvifActor") String actor, @RequestParam String profile) {
        String id = lab.ownedFixtureSession(actor);
        var archive = recorder.optional();
        if (archive == null) return AjaxResult.success(new State(false, false, "站点未启用云端录像"));
        return AjaxResult.success(new State(true, execute(() -> archive.onvifIsRecording(stream(actor, id, profile))), ""));
    }

    @PostMapping("/start")
    public AjaxResult<State> start(@RequestAttribute("onvifActor") String actor, @RequestBody ProfileRequest profile) {
        boolean sub = lane(profile.profile());
        String id = lab.ownedFixtureSession(actor);
        String stream = OnvifLabCloudRecorder.stream(actor, id, sub);
        var uri = lab.ownedFixtureStream(actor, sub);
        verifySession(actor, id);
        execute(() -> { recorder.start(stream, uri); return null; });
        // A stop/restart between SOAP and ZLM must not leave an orphan using a shared synthetic publisher.
        try {
            verifySession(actor, id);
        } catch (ResponseStatusException changed) {
            recorder.stopSession(actor, id);
            throw changed;
        }
        return AjaxResult.success(new State(true, true, ""));
    }

    @PostMapping("/stop")
    public AjaxResult<State> stop(@RequestAttribute("onvifActor") String actor, @RequestBody ProfileRequest profile) {
        String stream = stream(actor, lab.ownedFixtureSession(actor), profile.profile());
        execute(() -> { recorder.stop(stream); return null; });
        return AjaxResult.success(new State(true, false, ""));
    }

    @GetMapping("/clips")
    public AjaxResult<List<CloudRecordingService.Clip>> clips(@RequestAttribute("onvifActor") String actor, @RequestParam String profile,
        @RequestParam long from, @RequestParam long to) {
        String id = lab.ownedFixtureSession(actor);
        String stream = stream(actor, id, profile);
        try {
            var result = execute(() -> recorder.required().listOnvif(stream, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to)));
            verifySession(actor, id);
            return AjaxResult.success(result);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择不超过 7 天的有效时间段");
        }
    }

    @PostMapping("/grant")
    public ResponseEntity<AjaxResult<Map<String, String>>> grant(@RequestAttribute("onvifActor") String actor, @RequestBody GrantRequest request) {
        String id = lab.ownedFixtureSession(actor);
        String stream = stream(actor, id, request.profile());
        try {
            String ticket = execute(() -> recorder.required().grantOnvif(stream, request.key()));
            verifySession(actor, id);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(Map.of("ticket", ticket)));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "录像不存在或不属于本次模拟设备码流");
        }
    }

    private void verifySession(String actor, String expected) {
        if (!expected.equals(lab.ownedFixtureSession(actor))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模拟 Server 会话已切换");
        }
    }

    private static String stream(String actor, String session, String profile) {
        return OnvifLabCloudRecorder.stream(actor, session, lane(profile));
    }

    private static boolean lane(String profile) {
        if ("main".equals(profile)) return false;
        if ("sub".equals(profile)) return true;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择模拟主码流或辅码流");
    }

    private static <T> T execute(ArchiveAction<T> action) {
        try { return action.run(); }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "录像操作中断，请刷新状态");
        } catch (IOException | com.alibaba.fastjson2.JSONException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "云端录像服务未能完成请求");
        }
    }

    private interface ArchiveAction<T> { T run() throws IOException, InterruptedException; }
    record State(boolean available, boolean recording, String reason) {}
    record ProfileRequest(String profile) {}
    record GrantRequest(String profile, String key) {}
}
