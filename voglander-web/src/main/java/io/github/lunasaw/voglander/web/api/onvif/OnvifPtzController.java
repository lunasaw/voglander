package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Uses the same bearer-authenticated ONVIF operation permissions as camera inspection and preview. */
@RestController
@RequestMapping("/api/v1/onvif/devices/{id}/ptz")
public class OnvifPtzController {
    record ProfileRequest(String profile, OnvifSoap.Credentials credentials) {}
    record MoveRequest(String profile, OnvifSoap.Credentials credentials, String mode, Double pan, Double tilt, Double zoom) {}
    record SetPresetRequest(String profile, OnvifSoap.Credentials credentials, String name, String preset) {}
    record PresetRequest(String profile, OnvifSoap.Credentials credentials, String preset) {}
    record PresetResult(String token) {}

    private final OnvifRegistry registry;
    private final OnvifPtz ptz;

    OnvifPtzController(OnvifRegistry registry, OnvifPtz ptz) { this.registry = registry; this.ptz = ptz; }

    @PostMapping("/status")
    public AjaxResult<PtzClient.Status> status(@PathVariable String id, @RequestBody ProfileRequest request) {
        return AjaxResult.success(ptz.status(endpoint(id), request.profile(), request.credentials()));
    }

    @PostMapping("/move")
    public AjaxResult<Void> move(@PathVariable String id, @RequestBody MoveRequest request) {
        ptz.move(endpoint(id), request.profile(), request.credentials(), request.mode(), request.pan(), request.tilt(), request.zoom());
        return AjaxResult.success();
    }

    @PostMapping("/stop")
    public AjaxResult<Void> stop(@PathVariable String id, @RequestBody ProfileRequest request) {
        ptz.stop(endpoint(id), request.profile(), request.credentials());
        return AjaxResult.success();
    }

    @PostMapping("/presets")
    public AjaxResult<List<PtzClient.Preset>> presets(@PathVariable String id, @RequestBody ProfileRequest request) {
        return AjaxResult.success(ptz.presets(endpoint(id), request.profile(), request.credentials()));
    }

    @PostMapping("/presets/set")
    public AjaxResult<PresetResult> setPreset(@PathVariable String id, @RequestBody SetPresetRequest request) {
        return AjaxResult.success(new PresetResult(ptz.setPreset(endpoint(id), request.profile(), request.credentials(), request.name(), request.preset())));
    }

    @PostMapping("/presets/goto")
    public AjaxResult<Void> gotoPreset(@PathVariable String id, @RequestBody PresetRequest request) {
        ptz.gotoPreset(endpoint(id), request.profile(), request.credentials(), request.preset());
        return AjaxResult.success();
    }

    @PostMapping("/presets/remove")
    public AjaxResult<Void> removePreset(@PathVariable String id, @RequestBody PresetRequest request) {
        ptz.deletePreset(endpoint(id), request.profile(), request.credentials(), request.preset());
        return AjaxResult.success();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    private String endpoint(String id) { return registry.get(id).address(); }
}
