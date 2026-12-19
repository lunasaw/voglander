package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/onvif/devices/{id}/events")
public class OnvifEventController {
    private final OnvifRegistry registry;
    private final OnvifEventService events;

    OnvifEventController(OnvifRegistry registry, OnvifEventService events) {
        this.registry = registry;
        this.events = events;
    }

    @GetMapping
    public AjaxResult<OnvifEventService.State> state(@PathVariable String id, @RequestAttribute("onvifActor") String owner) {
        return AjaxResult.success(events.state(registry.get(id), owner));
    }

    @PostMapping("/subscribe")
    public AjaxResult<OnvifEventService.State> subscribe(@PathVariable String id, @RequestAttribute("onvifActor") String owner,
        @RequestBody OnvifSoap.Credentials credentials) {
        return AjaxResult.success(events.subscribeRegistered(registry.get(id), owner, credentials));
    }

    @PostMapping("/pull")
    public AjaxResult<OnvifEventService.State> pull(@PathVariable String id, @RequestAttribute("onvifActor") String owner,
        @RequestBody OnvifSoap.Credentials credentials) {
        return AjaxResult.success(events.pullRegistered(registry.get(id), owner, credentials));
    }

    @PostMapping("/renew")
    public AjaxResult<OnvifEventService.State> renew(@PathVariable String id, @RequestAttribute("onvifActor") String owner,
        @RequestBody OnvifSoap.Credentials credentials) {
        return AjaxResult.success(events.renew(registry.get(id), owner, credentials));
    }

    @PostMapping("/unsubscribe")
    public AjaxResult<OnvifEventService.State> unsubscribe(@PathVariable String id, @RequestAttribute("onvifActor") String owner,
        @RequestBody OnvifSoap.Credentials credentials) {
        return AjaxResult.success(events.unsubscribe(registry.get(id), owner, credentials));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }
}
