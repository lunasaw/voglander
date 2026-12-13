package io.github.lunasaw.voglander.web.api.live.controller;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

@RestController
@RequestMapping("/api/v1/cloud-recordings")
@ConditionalOnProperty(name = "voglander.cloud-recordings.enabled", havingValue = "true")
public class CloudRecordingController {
    private static final String INVALID_WINDOW = "无效的录像日期或设备";
    private static final String CLIP_NOT_FOUND = "录像不存在或不属于该通道";
    private final CloudRecordingService recordings;

    public CloudRecordingController(CloudRecordingService recordings) {
        this.recordings = recordings;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        var status = error.getStatusCode();
        String reason = HttpStatus.NOT_FOUND.equals(status) ? CLIP_NOT_FOUND : INVALID_WINDOW;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(status.value(), reason));
    }

    @GetMapping("/list")
    public AjaxResult<List<CloudRecordingService.Clip>> list(@RequestParam("deviceId") String device,
                                                            @RequestParam("channelId") String channel,
                                                            @RequestParam("from") long from,
                                                            @RequestParam("to") long to) throws IOException {
        try {
            return AjaxResult.success(recordings.list(device, channel, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to)));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, INVALID_WINDOW, e);
        }
    }

    @GetMapping("/timeline")
    public AjaxResult<CloudRecordingService.Timeline> timeline(@RequestParam("deviceId") String device,
        @RequestParam("channelId") String channel, @RequestParam("from") long from, @RequestParam("to") long to) throws IOException {
        try {
            return AjaxResult.success(recordings.timeline(device, channel, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to)));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, INVALID_WINDOW, e);
        }
    }

    @PostMapping("/grant")
    public ResponseEntity<AjaxResult<Map<String, String>>> grant(@RequestBody ClipRequest request) throws IOException {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                AjaxResult.success(Map.of("ticket", recordings.grant(request.deviceId(), request.channelId(), request.key()))));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, CLIP_NOT_FOUND);
        }
    }

    /** Browser video cannot send the console bearer header. The ticket is signed and scoped to one clip. */
    @GetMapping("/file/{key}")
    public ResponseEntity<Resource> file(@PathVariable("key") String key, @RequestParam(value = "ticket", required = false) String ticket) {
        try {
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("video/mp4"))
                .cacheControl(CacheControl.noStore()).header("Referrer-Policy", "no-referrer")
                .body(new FileSystemResource(recordings.redeem(key, ticket)));
        } catch (IllegalArgumentException | IOException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build();
        }
    }

    public record ClipRequest(String deviceId, String channelId, String key) {}
}
