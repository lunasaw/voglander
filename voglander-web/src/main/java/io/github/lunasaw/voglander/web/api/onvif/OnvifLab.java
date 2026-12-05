package io.github.lunasaw.voglander.web.api.onvif;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class OnvifLab {
    private static final Set<String> SERVER_OPERATIONS = Set.of(
        "GetDeviceInformation", "GetServices", "GetProfiles", "GetStreamUri", "ProbeMatches",
        "GetCapabilities", "GetSystemDateAndTime", "GetServiceCapabilities", "GetConfigurations",
        "GetConfiguration", "GetConfigurationOptions", "GetNodes", "GetNode", "GetStatus",
        "AbsoluteMove", "RelativeMove", "ContinuousMove", "Stop", "GetPresets", "SetPreset", "GotoPreset",
        "RemovePreset", "GetEventProperties", "CreatePullPointSubscription", "PullMessages", "Renew", "Unsubscribe",
        "SetSynchronizationPoint", "GetRecordings", "GetRecordingConfiguration", "GetReplayUri");
    private final OnvifNetwork network;
    private final OnvifSoap soap;
    private final SseEventBus sse;
    private final OnvifPtz ptz;
    private final OnvifEventService deviceEvents;
    private final OnvifMedia media;
    private final OnvifLabCloudRecorder cloudRecorder;
    private final String mediaNode;
    private final Map<String, Long> previews = new HashMap<>();
    private final String simulatorJar;
    private final String main;
    private final String sub;
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final AtomicLong ids = new AtomicLong();
    private Process process;
    private String owner;
    private String endpoint;
    private String labCameraId;

    record ServerState(boolean configured, boolean running, boolean owned, String endpoint) {}
    record ClientResult(String model, int profiles, String selected, boolean streamResolved) {}

    OnvifLab(OnvifNetwork network, OnvifSoap soap, SseEventBus sse, OnvifPtz ptz, OnvifEventService deviceEvents, OnvifMedia media, OnvifLabCloudRecorder cloudRecorder,
        @Value("${voglander.onvif.lab-media-node:zlm-product}") String mediaNode,
        @Value("${voglander.onvif.lab-server-jar:}") String simulatorJar,
        @Value("${voglander.onvif.lab-main-rtsp:}") String main,
        @Value("${voglander.onvif.lab-sub-rtsp:}") String sub) {
        this.network = network;
        this.soap = soap;
        this.sse = sse;
        this.ptz = ptz;
        this.deviceEvents = deviceEvents;
        this.media = media;
        this.cloudRecorder = cloudRecorder;
        this.mediaNode = mediaNode;
        this.simulatorJar = simulatorJar;
        this.main = main;
        this.sub = sub;
    }

    private boolean configured() {
        return !simulatorJar.isBlank() && Path.of(simulatorJar).isAbsolute() && Files.isRegularFile(Path.of(simulatorJar))
            && main.startsWith("rtsp://127.0.0.1:") && sub.startsWith("rtsp://127.0.0.1:");
    }

    synchronized ServerState state(String actor) {
        boolean running = process != null && process.isAlive();
        boolean owned = running && actor.equals(owner);
        return new ServerState(configured(), running, owned, owned ? endpoint : null);
    }

    synchronized ServerState start(String actor) {
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ONVIF Lab Server 未配置");
        if (process != null && process.isAlive()) {
            if (!actor.equals(owner)) throw new ResponseStatusException(HttpStatus.CONFLICT, "另一个用户正在使用模拟 Server");
            return state(actor);
        }
        if (process != null) closeProcess();
        String run = UUID.randomUUID().toString();
        var ready = new CompletableFuture<String>();
        Process child = null;
        try {
            // Only a deployment-configured executable and loopback test sources. Never execute input from the UI.
            var command = new ProcessBuilder(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms16m", "-Xmx128m", "-XX:ActiveProcessorCount=2", "-Dsun.net.httpserver.nodelay=true",
                "-jar", simulatorJar,
                "--name", "ONVIF synthetic test camera", "--bind", "127.0.0.1", "--http-port", "0",
                "--discovery-port", "0", "--main-rtsp", main, "--sub-rtsp", sub)).redirectErrorStream(true);
            var env = command.environment();
            env.clear();
            env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
            child = command.start();
            Process running = child;
            reader.execute(() -> consume(running, actor, run, ready));
            endpoint = ready.get(5, TimeUnit.SECONDS);
            owner = actor;
            labCameraId = "lab-" + run;
            process = child;
            event(actor, run, "server", "Start", true);
            return state(actor);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (child != null) child.destroyForcibly();
            event(actor, run, "server", "Start", false);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法启动模拟 Server");
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(OnvifLab.class).warn("ONVIF simulator launch failed: {}", e.getClass().getSimpleName());
            if (child != null) child.destroyForcibly();
            event(actor, run, "server", "Start", false);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法启动模拟 Server");
        }
    }

    private void consume(Process child, String actor, String run, CompletableFuture<String> ready) {
        try (var input = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = input.readLine()) != null;) {
                if (line.length() > 4096) continue;
                if (!line.startsWith("{")) continue;
                var obj = JSON.parseObject(line);
                if ("ready".equals(obj.getString("event"))) {
                    String url = obj.getString("endpoint");
                    if (url != null && url.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/onvif/device_service")) ready.complete(url);
                } else if ("soap".equals(obj.getString("event")) || "discovery".equals(obj.getString("event"))) {
                    String op = obj.getString("operation");
                    if (SERVER_OPERATIONS.contains(op)) event(actor, run, "server", op, obj.getBooleanValue("success"));
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Do not forward child log text. Only the protocol allowlist goes to SSE.
        } finally {
            ready.completeExceptionally(new IllegalStateException("simulator exited"));
        }
    }

    synchronized void stop(String actor) {
        if (process == null || !process.isAlive()) return;
        if (!actor.equals(owner)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只能停止自己启动的模拟 Server");
        closeProcess();
        event(actor, UUID.randomUUID().toString(), "server", "Stop", true);
    }

    ClientResult run(String actor, String endpoint, OnvifSoap.Credentials credentials) {
        String run = UUID.randomUUID().toString();
        var target = network.device(endpoint);
        synchronized (this) {
            if (process != null && process.isAlive() && !actor.equals(owner)) {
                var simulator = java.net.URI.create(this.endpoint);
                if (target.getHost().equals(simulator.getHost()) && target.getPort() == simulator.getPort()) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到对应的 Lab Server");
                }
            }
        }
        event(actor, run, "client", "Connect", true);
        try {
            var information = soap.inspect(target, credentials);
            event(actor, run, "client", "GetDeviceInformation", true);
            event(actor, run, "client", "GetProfiles", !information.profiles().isEmpty());
            if (information.profiles().isEmpty()) return new ClientResult(information.model(), 0, "", false);
            var profile = information.profiles().get(0);
            soap.stream(target, profile.token(), credentials);
            event(actor, run, "client", "GetStreamUri", true);
            return new ClientResult(information.model(), information.profiles().size(), profile.name(), true);
        } catch (ResponseStatusException error) {
            event(actor, run, "client", "ProtocolCheck", false);
            throw error;
        }
    }

    synchronized String ownedFixtureSession(String actor) {
        return ownedCamera(actor).id();
    }

    synchronized java.net.URI ownedFixtureStream(String actor, boolean substream) {
        var camera = ownedCamera(actor);
        var target = network.device(camera.address());
        String lane = substream ? "sub" : "main";
        var resolved = soap.stream(target, lane, null);
        var expected = java.net.URI.create(substream ? sub : main);
        if (!expected.equals(resolved)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模拟器返回的码流与配置不一致");
        }
        return resolved;
    }

    synchronized OnvifMedia.Preview startPreview(String actor, String lane) {
        var camera = ownedCamera(actor);
        if (!"main".equals(lane) && !"sub".equals(lane)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择模拟主码流或辅码流");
        }
        previews.values().removeIf(expiresAt -> expiresAt <= System.currentTimeMillis());
        if (previews.size() >= 2) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先停止已有 Lab 预览");
        }
        var resolved = ownedFixtureStream(actor, "sub".equals(lane));
        var active = media.start(camera, resolved, null, actor);
        previews.put(active.stream(), active.expiresAt());
        event(actor, UUID.randomUUID().toString(), "client", "LabPreviewStarted", true);
        return active;
    }

    synchronized void stopPreview(String actor, String stream) {
        var camera = ownedCamera(actor);
        if (stream == null || !stream.matches("[0-9a-f]{32}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的 Lab 预览编号");
        }
        if (!previews.containsKey(stream)) return;
        media.stop(camera.id(), stream, actor);
        previews.remove(stream);
        event(actor, UUID.randomUUID().toString(), "client", "LabPreviewStopped", true);
    }

    private OnvifRegistry.Camera ownedCamera(String actor) {
        if (process == null || !process.isAlive() || !actor.equals(owner)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "请先启动自己的 ONVIF Lab Server");
        }
        return new OnvifRegistry.Camera(labCameraId, "ONVIF Lab", mediaNode, endpoint);
    }

    /** Physical state assertions run only against the caller-owned loopback simulator, never a URL from UI. */
    synchronized Map<String, Boolean> verifyControls(String actor) {
        var labCamera = ownedCamera(actor);
        String run = UUID.randomUUID().toString();
        String target = labCamera.address();
        Map<String, Boolean> result = new java.util.LinkedHashMap<>();
        String profile = soap.inspect(network.device(target), null).profiles().stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模拟 Server 未返回媒体配置")).token();
        String preset = null;
        try {
            var original = ptz.status(target, profile, null).position();
            preset = ptz.setPreset(target, profile, null, "Lab acceptance", null);
            final String saved = preset;
            boolean listed = ptz.presets(target, profile, null).stream().anyMatch(item -> saved.equals(item.token()));
            double movedPan = original.pan() >= 0 ? original.pan() - .2 : original.pan() + .2;
            ptz.move(target, profile, null, "absolute", movedPan, original.tilt(), original.zoom());
            ptz.stop(target, profile, null);
            var stopped = ptz.status(target, profile, null);
            boolean changed = Math.abs(stopped.position().pan() - movedPan) < .001;
            boolean idle = "IDLE".equals(stopped.panTiltState()) && "IDLE".equals(stopped.zoomState());
            ptz.gotoPreset(target, profile, null, preset);
            boolean restored = Math.abs(ptz.status(target, profile, null).position().pan() - original.pan()) < .001;
            ptz.deletePreset(target, profile, null, preset);
            preset = null;
            boolean removed = ptz.presets(target, profile, null).stream().noneMatch(item -> saved.equals(item.token()));
            result.put("ptzMovementAndStop", changed && idle);
            result.put("presetLifecycle", listed && restored && removed);
        } catch (ResponseStatusException failed) {
            result.put("ptzMovementAndStop", false);
            result.put("presetLifecycle", false);
        } finally {
            if (preset != null) {
                try { ptz.gotoPreset(target, profile, null, preset); }
                catch (ResponseStatusException ignored) { /* Continue cleanup. */ }
                try { ptz.deletePreset(target, profile, null, preset); }
                catch (ResponseStatusException ignored) { /* Lab process teardown releases all resources. */ }
            }
        }
        boolean subscribed = false;
        try {
            subscribed = "ACTIVE".equals(deviceEvents.subscribe(labCamera, actor, null).status());
            var notices = deviceEvents.pull(labCamera, actor, null).notices();
            boolean notification = notices.stream().anyMatch(notice -> notice.data().containsKey("IsMotion"));
            boolean renewed = "ACTIVE".equals(deviceEvents.renew(labCamera, actor, null).status());
            boolean closed = "CLOSED".equals(deviceEvents.unsubscribe(labCamera, actor, null).status());
            subscribed = !closed;
            result.put("pullPointLifecycle", notification && renewed && closed);
        } catch (ResponseStatusException failed) {
            result.put("pullPointLifecycle", false);
        } finally {
            if (subscribed) {
                try { deviceEvents.unsubscribe(labCamera, actor, null); }
                catch (ResponseStatusException ignored) { /* Bounded device-side lease remains the fallback. */ }
            }
        }
        result.forEach((step, pass) -> event(actor, run, "client", step, pass));
        return Map.copyOf(result);
    }

    private void event(String actor, String run, String role, String step, boolean succeeded) {
        var data = new HashMap<String, Object>(Map.of(
            "actorId", actor, "taskId", run, "role", role, "step", step, "success", succeeded,
            "ts", System.currentTimeMillis(), "sn", ids.incrementAndGet()));
        sse.publish(new SseEvent("onviflab.trace", data));
    }

    @PreDestroy
    synchronized void shutdown() {
        closeProcess();
        reader.shutdownNow();
    }

    private void closeProcess() {
        if (process != null) {
            if (cloudRecorder != null) cloudRecorder.stopSession(owner, labCameraId);
            for (String stream : previews.keySet()) {
                try { media.stop(labCameraId, stream, owner); }
                catch (RuntimeException ignored) { /* The media lease still has a hard expiry. */ }
            }
            previews.clear();
            process.destroy();
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException ex) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
            process = null;
            endpoint = null;
            labCameraId = null;
            owner = null;
        }
    }
}
