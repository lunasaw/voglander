package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Active GetDeviceInformation probes: not a SIP heartbeat or an inference from discovery. */
@TechnicalScheduler(category = TechnicalScheduler.Category.PROTOCOL)
@RestController
@RequestMapping("/api/v1/onvif/devices/{id}/presence")
class OnvifPresence {
    record Status(String state, long checkedAt, Long lastSeenAt, int failedProbes, boolean monitoring) {}
    private static final Status OFFLINE_EXAMPLE = new Status("offline", 0L, null, 0, false);
    private record Stored(String address, String node, Status status) {}

    /** One local PullPoint generation. Probes retain the observation they started under. */
    static final class Observation {
        private final OnvifRegistry.Camera camera;
        private int failures;
        private volatile DeviceEventGapReasonEnum interruption;

        Observation(OnvifRegistry.Camera camera) {
            this.camera = camera;
        }

        DeviceEventGapReasonEnum interruption() {
            return interruption;
        }

        /** Serialized with the HTTP sample, but count only this generation's failures. */
        private void record(OnvifRegistry.Camera checked, String state) {
            if (interruption != null || !camera.id().equals(checked.id()) || !camera.node().equals(checked.node())
                    || !camera.address().equals(checked.address())) return;
            failures = "unreachable".equals(state) ? failures + 1 : 0;
            if ("identity-changed".equals(state)) interruption = DeviceEventGapReasonEnum.OBSERVATION_GAP;
            if (failures >= 2) interruption = DeviceEventGapReasonEnum.OFFLINE;
        }
    }

    private final OnvifRegistry registry;
    private final OnvifNetwork network;
    private final OnvifCredentialBook credentials;
    private final OnvifSoap soap;
    private final boolean monitoring;
    private final Clock clock;
    private final Semaphore slots = new Semaphore(2);
    private final Map<String, Stored> samples = new java.util.LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, Observation> observations = new ConcurrentHashMap<>();
    private String cursor = "";

    OnvifPresence(OnvifRegistry registry, OnvifNetwork network, OnvifCredentialBook credentials, OnvifSoap soap,
                  @Value("${voglander.onvif.presence-monitoring:false}") boolean monitoring) {
        this.registry = registry;
        this.network = network;
        this.credentials = credentials;
        this.soap = soap;
        this.monitoring = monitoring;
        this.clock = Clock.systemUTC();
    }

    void watch(Observation observation) {
        observations.put(observation.camera.id(), observation);
    }

    /** Serialize the handoff with probe completion. A confirmed interruption must still drain this session. */
    boolean replaceAfterGap(Observation previous, Observation next) {
        synchronized (samples) {
            return previous.interruption() == null && observations.replace(previous.camera.id(), previous, next);
        }
    }

    void unwatch(Observation observation) {
        observations.remove(observation.camera.id(), observation);
    }

    @GetMapping
    public AjaxResult<Status> get(@PathVariable String id) {
        return AjaxResult.success(read(registry.get(id)));
    }

    @PostMapping("/probe")
    public AjaxResult<Status> probe(@PathVariable String id,
                            @RequestBody(required = false) OnvifSoap.Credentials oneOff) {
        var observation = observations.get(id);
        var camera = registry.get(id);
        if (camera.offlineExample()) return AjaxResult.success(OFFLINE_EXAMPLE);
        var auth = oneOff != null && oneOff.username() != null && !oneOff.username().isBlank()
            ? oneOff : trustedRule(camera);
        return AjaxResult.success(check(camera, auth, observation));
    }

    /** Bounded and opt-in. No periodic credential request for unmanaged or unconfirmed endpoints. */
    @Scheduled(fixedDelayString = "${voglander.onvif.presence-delay-ms:30000}",
               initialDelayString = "${voglander.onvif.presence-delay-ms:30000}")
    public synchronized void monitor() {
        if (!monitoring || !network.enabled()) return;
        List<OnvifRegistry.Camera> cameras = registry.list();
        var sorted = new TreeMap<String, OnvifRegistry.Camera>();
        for (var camera : cameras) sorted.put(camera.id(), camera);
        if (sorted.isEmpty()) { cursor = ""; return; }
        var next = new java.util.ArrayList<>(sorted.tailMap(cursor, false).values());
        next.addAll(sorted.headMap(cursor, true).values());
        int attempted = 0;
        for (var camera : next) {
            cursor = camera.id();
            if (camera.offlineExample()) continue;
            try {
                var observation = observations.get(camera.id());
                var auth = trustedRule(camera);
                if (auth == null) continue;
                check(camera, auth, observation);
                if (++attempted >= 3) break;
            } catch (ResponseStatusException ignored) {
                // Removed/changed device, invalid configuration or an occupied slot are not evidence of an outage.
            }
        }
    }

    private OnvifSoap.Credentials trustedRule(OnvifRegistry.Camera camera) {
        if (!credentials.available()) return null;
        var trust = credentials.trust(camera);
        if (trust == null) return null;
        var endpoint = network.device(camera.address());
        return credentials.match(trust, endpoint)
            .map(rule -> credentials.credentials(rule.id(), camera.node(), endpoint, trust.manufacturer()))
            .orElse(null);
    }

    private Status check(OnvifRegistry.Camera camera, OnvifSoap.Credentials auth, Observation observation) {
        if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "当前有其他设备正在检测");
        try {
            var endpoint = network.device(camera.address());
            var trust = credentials.available() ? credentials.trust(camera) : null;
            try {
                var info = soap.identity(endpoint, auth);
                if (info.serial() == null || info.serial().isBlank()) return record(camera, "unverified", observation);
                if (trust != null && (!trust.serial().equals(info.serial().strip())
                    || !trust.manufacturer().equals(OnvifCredentialPolicy.vendor(info.manufacturer())))) {
                    return record(camera, "identity-changed", observation);
                }
                return record(camera, "online", observation);
            } catch (ResponseStatusException error) {
                int status = error.getStatusCode().value();
                if (status == 422) return record(camera, "authentication-required", observation);
                if (status == 504) return record(camera, "unreachable", observation);
                if (status == 502) return record(camera, "unverified", observation);
                throw error;
            }
        } finally {
            slots.release();
        }
    }

    private Status read(OnvifRegistry.Camera camera) {
        if (camera.offlineExample()) return OFFLINE_EXAMPLE;
        synchronized (samples) {
            var sample = samples.get(camera.id());
            if (sample != null && sample.address.equals(camera.address()) && sample.node.equals(camera.node())) return sample.status;
            return new Status("unknown", 0L, null, 0, monitoring);
        }
    }

    private Status record(OnvifRegistry.Camera camera, String state, Observation observation) {
        synchronized (samples) {
            var previous = read(camera);
            long now = clock.millis();
            int failures = "unreachable".equals(state) ? Math.min(100, previous.failedProbes + 1) : 0;
            String current = failures >= 2 ? "offline" : state;
            Long seen = "online".equals(state) ? Long.valueOf(now) : previous.lastSeenAt;
            var result = new Status(current, now, seen, failures, monitoring);
            if (observation != null) observation.record(camera, state);
            samples.put(camera.id(), new Stored(camera.address(), camera.node(), result));
            while (samples.size() > 1024) samples.remove(samples.keySet().iterator().next());
            return result;
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }
}
