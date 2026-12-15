package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import java.net.URI;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/onvif")
public class OnvifController {
    record State(boolean enabled, boolean discovery, boolean nativeUri, boolean credentialManagement) {}
    record Target(String name, String node, String address) {}
    record UriView(String address, boolean parametersHidden) {}
    record LabRequest(String address, OnvifSoap.Credentials credentials) {}
    record ProfileRequest(String profile, OnvifSoap.Credentials credentials) {}

    private final OnvifNetwork network;
    private final OnvifRegistry registry;
    private final OnvifMedia media;
    private final OnvifSoap soap;
    private final OnvifLab lab;
    private final OnvifEnrollment enrollment;

    public OnvifController(OnvifNetwork network, OnvifRegistry registry, OnvifMedia media, OnvifSoap soap, OnvifLab lab, OnvifEnrollment enrollment) {
        this.network = network;
        this.registry = registry;
        this.media = media;
        this.soap = soap;
        this.lab = lab;
        this.enrollment = enrollment;
    }

    @GetMapping("/state")
    public AjaxResult<State> state(@RequestAttribute("onvifActor") String actor) {
        return AjaxResult.success(new State(network.enabled(), media.canDiscover(), media.nativeUriEnabled(), "1".equals(actor)));
    }

    @GetMapping("/nodes")
    public AjaxResult<List<OnvifMedia.NodeOption>> nodes() { return AjaxResult.success(media.options()); }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<AjaxResult<Void>> unexpected(RuntimeException error) {
        org.slf4j.LoggerFactory.getLogger(OnvifController.class).warn("ONVIF request failed: {}", error.getClass().getSimpleName());
        return ResponseEntity.internalServerError().body(AjaxResult.error(500, "无法完成 ONVIF 操作"));
    }

    @GetMapping("/devices")
    public AjaxResult<List<OnvifRegistry.Camera>> devices() { return AjaxResult.success(registry.list()); }

    @GetMapping("/devices/{id}")
    public AjaxResult<OnvifRegistry.Camera> device(@PathVariable String id) {
        return AjaxResult.success(registry.get(id));
    }

    @PostMapping("/discovery")
    public AjaxResult<List<OnvifMedia.Discovery>> discover(@RequestParam String node) {
        return AjaxResult.success(media.discover(node));
    }

    @PostMapping("/devices")
    public AjaxResult<OnvifRegistry.Camera> add(@RequestBody Target target) { return save(null, target); }

    @PutMapping("/devices/{id}")
    public AjaxResult<OnvifRegistry.Camera> edit(@PathVariable String id, @RequestBody Target target) { return save(id, target); }

    private AjaxResult<OnvifRegistry.Camera> save(String id, Target target) {
        try {
            return AjaxResult.success(enrollment.save(id, target.name(), target.node(), target.address()));
        } catch (OnvifRegistry.RegistrationConstraint constraint) {
            // Only manual registration exposes the sanitized system-error response.
            throw registry.manualFailure(constraint);
        }
    }

    @DeleteMapping("/devices/{id}")
    public AjaxResult<Void> delete(@PathVariable String id) {
        registry.delete(id);
        return AjaxResult.success();
    }

    @PostMapping("/devices/{id}/information")
    public AjaxResult<OnvifSoap.Information> information(@PathVariable String id, @RequestBody OnvifSoap.Credentials credentials) {
        return AjaxResult.success(soap.inspect(endpoint(id), credentials));
    }

    @PostMapping("/devices/{id}/stream-uri")
    public AjaxResult<UriView> streamUri(@PathVariable String id, @RequestBody ProfileRequest request) {
        var camera = registry.get(id);
        URI uri = resolve(camera, request);
        // Camera URIs may contain bearer-style query tokens. Return only a share-safe address.
        String address = uri.toASCIIString();
        int query = address.indexOf('?');
        return AjaxResult.success(new UriView(query < 0 ? address : address.substring(0, query), query >= 0));
    }

    @PostMapping("/devices/{id}/preview")
    public AjaxResult<OnvifMedia.Preview> preview(@PathVariable String id, @RequestBody ProfileRequest request,
        @RequestAttribute("onvifActor") String actor) {
        var camera = registry.get(id);
        URI uri = resolve(camera, request);
        return AjaxResult.success(media.start(camera, uri, request.credentials(), actor));
    }

    @DeleteMapping("/devices/{id}/preview/{stream}")
    public AjaxResult<Void> stop(@PathVariable String id, @PathVariable String stream, @RequestAttribute("onvifActor") String actor) {
        if (!stream.matches("[0-9a-f]{32}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的预览编号");
        media.stop(id, stream, actor);
        return AjaxResult.success();
    }

    @GetMapping("/lab/server")
    public AjaxResult<OnvifLab.ServerState> labState(@RequestAttribute("onvifActor") String actor) {
        return AjaxResult.success(lab.state(actor));
    }

    @PostMapping("/lab/server")
    public AjaxResult<OnvifLab.ServerState> labStart(@RequestAttribute("onvifActor") String actor) {
        return AjaxResult.success(lab.start(actor));
    }

    @DeleteMapping("/lab/server")
    public AjaxResult<Void> labStop(@RequestAttribute("onvifActor") String actor) {
        lab.stop(actor);
        return AjaxResult.success();
    }

    @PostMapping("/lab/client")
    public AjaxResult<OnvifLab.ClientResult> labClient(@RequestAttribute("onvifActor") String actor, @RequestBody LabRequest request) {
        return AjaxResult.success(lab.run(actor, request.address(), request.credentials()));
    }

    @PostMapping("/lab/server/preview/{lane}")
    public AjaxResult<OnvifMedia.Preview> labPreview(@PathVariable String lane,
        @RequestAttribute("onvifActor") String actor) {
        return AjaxResult.success(lab.startPreview(actor, lane));
    }

    @DeleteMapping("/lab/server/preview/{stream}")
    public AjaxResult<Void> labStopPreview(@PathVariable String stream, @RequestAttribute("onvifActor") String actor) {
        lab.stopPreview(actor, stream);
        return AjaxResult.success();
    }

    @PostMapping("/lab/client/verify-controls")
    public AjaxResult<java.util.Map<String, Boolean>> labVerifyControls(@RequestAttribute("onvifActor") String actor) {
        return AjaxResult.success(lab.verifyControls(actor));
    }

    private URI resolve(OnvifRegistry.Camera camera, ProfileRequest request) {
        URI target = network.device(camera.address());
        if (request.profile() == null || request.profile().isEmpty()) {
            // Validate the camera-advertised service before handing the target to the node.
            var info = soap.inspect(target, request.credentials());
            if (media.regionalRouteEnabled(camera)) {
                var profile = info.profiles().stream().findFirst().orElseThrow();
                return soap.stream(target, profile.token(), request.credentials());
            }
            return media.defaultUri(camera, target, request.credentials());
        }
        return soap.stream(target, request.profile(), request.credentials());
    }

    private URI endpoint(String id) { return network.device(registry.get(id).address()); }
}
