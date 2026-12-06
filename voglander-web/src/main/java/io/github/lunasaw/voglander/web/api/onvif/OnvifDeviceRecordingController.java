package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.onvif.client.RecordingClient;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Device-side archives are independent of the platform's cloud-recording endpoints. */
@RestController
@RequestMapping("/api/v1/onvif/devices/{id}/recordings")
public class OnvifDeviceRecordingController {
    private final OnvifDeviceRecording recording;

    public OnvifDeviceRecordingController(OnvifDeviceRecording recording) {
        this.recording = recording;
    }

    @PostMapping("/capabilities")
    public AjaxResult<OnvifDeviceRecording.Capabilities> capabilities(@PathVariable String id,
            @RequestBody OnvifSoap.Credentials auth) {
        return AjaxResult.success(recording.capabilities(id, auth));
    }

    @PostMapping("/search")
    public AjaxResult<List<RecordingClient.Coverage>> search(@PathVariable String id,
            @RequestBody OnvifDeviceRecording.Query query) {
        return AjaxResult.success(recording.search(id, query));
    }

    @PostMapping("/playback")
    public AjaxResult<OnvifMedia.Preview> playback(@PathVariable String id, @RequestBody OnvifDeviceRecording.Playback input,
            @RequestAttribute("onvifActor") String actor) {
        return AjaxResult.success(recording.play(id, input, actor));
    }

    @DeleteMapping("/playback/{stream}")
    public AjaxResult<Void> stop(@PathVariable String id, @PathVariable String stream,
            @RequestAttribute("onvifActor") String actor) {
        recording.stopPlayback(id, stream, actor);
        return AjaxResult.success();
    }

    @PostMapping("/jobs")
    public AjaxResult<List<RecordingClient.Job>> jobs(@PathVariable String id, @RequestBody OnvifSoap.Credentials auth) {
        return AjaxResult.success(recording.jobs(id, auth));
    }

    @PostMapping("/jobs/state")
    public AjaxResult<RecordingClient.JobState> jobState(@PathVariable String id,
            @RequestBody OnvifDeviceRecording.JobQuery query) {
        return AjaxResult.success(recording.state(id, query));
    }

    @PutMapping("/jobs/mode")
    public AjaxResult<RecordingClient.JobState> jobMode(@PathVariable String id,
            @RequestBody OnvifDeviceRecording.JobAction action) {
        return AjaxResult.success(recording.mode(id, action));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }
}
