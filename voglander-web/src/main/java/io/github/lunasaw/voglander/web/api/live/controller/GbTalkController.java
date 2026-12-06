package io.github.lunasaw.voglander.web.api.live.controller;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk.GbTalkRtp;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk.GbTalkService;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/live/talk")
public class GbTalkController {
    private final GbTalkService talk;
    private final AuthenticatedUserResolver auth;

    public GbTalkController(GbTalkService talk, AuthenticatedUserResolver auth) {
        this.talk = talk;
        this.auth = auth;
    }

    public record Target(String deviceId, String channelId, boolean duplex) {}

    @GetMapping("/capability")
    public AjaxResult<Boolean> capability(@RequestHeader("Authorization") String authorization,
        @RequestParam String deviceId, @RequestParam String channelId) {
        return AjaxResult.success(canTalk(authorization) && talk.enabled(deviceId, channelId));
    }

    @PostMapping
    public AjaxResult<GbTalkService.State> start(@RequestHeader("Authorization") String authorization, @RequestBody Target target) {
        return AjaxResult.success(talk.start(target.deviceId(), target.channelId(), operator(authorization), target.duplex()));
    }

    @GetMapping("/{id}")
    public AjaxResult<GbTalkService.State> status(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        return AjaxResult.success(talk.status(id, operator(authorization)));
    }

    @GetMapping("/{id}/audio")
    public ResponseEntity<byte[]> downlink(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        byte[] pcm = talk.downlink(id, operator(authorization));
        if (pcm.length == 0) return ResponseEntity.noContent().build();
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
            .contentType(MediaType.APPLICATION_OCTET_STREAM).body(pcm);
    }

    @PostMapping(path = "/{id}/audio", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Void> audio(@RequestHeader("Authorization") String authorization, @PathVariable String id,
         HttpServletRequest request) throws IOException {
        String owner = operator(authorization);
        int limit = 5 * GbTalkRtp.PCM_BYTES;
        if (request.getContentLengthLong() > limit)
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "音频块过大");
        talk.status(id, owner);
        var bytes = request.getInputStream().readNBytes(limit + 1);
        talk.audio(id, owner, bytes);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> stop(@RequestHeader("Authorization") String authorization, @PathVariable String id) {
        talk.stop(id, operator(authorization));
        return ResponseEntity.noContent().build();
    }

    private boolean canTalk(String authorization) {
        var permissions = auth.resolveBearer(authorization).getPermissions();
        return permissions != null && permissions.contains("Device:Cmd:Broadcast");
    }

    private String operator(String authorization) {
        var actor = auth.resolveBearer(authorization);
        if (actor.getPermissions() == null || !actor.getPermissions().contains("Device:Cmd:Broadcast"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有语音喊话权限");
        return actor.getId().toString();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> denied(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(AjaxResult.error(e.getStatusCode().value(), e.getReason()));
    }
}
