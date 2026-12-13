package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.onvif.client.RecordingClient;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Separate synthetic device-owned archive, scoped to the active Lab owner and session. */
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
@RestController
@RequestMapping("/api/v1/onvif/lab/device-recording")
class OnvifLabDeviceArchive {
    static final String APP = "onvif-lab-device-archive";
    private final OnvifLab lab;
    private final OnvifDeviceRecording recording;
    private final OnvifMedia media;
    private final String jar;
    private final String node;
    private final String directory;
    private final int rtspPort;
    private final int rtmpPort;
    private Process publisher;
    private Fixture fixture;
    private String playback;
    private long expires;

    private record Fixture(String actor, String session, String token, Process process, Path directory,
                           OnvifRegistry.Camera camera, OnvifSoap.Credentials auth, URI replay) {}

    OnvifLabDeviceArchive(OnvifLab lab, OnvifDeviceRecording recording, OnvifMedia media,
        @Value("${voglander.onvif.lab-server-jar:}") String jar,
        @Value("${voglander.onvif.lab-media-node:zlm-product}") String node,
        @Value("${voglander.onvif.lab-device-archive-directory:}") String directory,
        @Value("${voglander.onvif.lab-device-archive-rtsp-port:18554}") int rtspPort,
        @Value("${voglander.onvif.lab-device-archive-rtmp-port:11935}") int rtmpPort) {
        this.lab = lab;
        this.recording = recording;
        this.media = media;
        this.jar = jar;
        this.node = node;
        this.directory = directory;
        this.rtspPort = rtspPort;
        this.rtmpPort = rtmpPort;
    }

    @PostMapping("/capabilities")
    synchronized AjaxResult<OnvifDeviceRecording.Capabilities> capabilities(@RequestAttribute("onvifActor") String actor) {
        var f = resolve(actor, true);
        return AjaxResult.success(recording.capabilities(f.camera(), f.auth()));
    }

    @PostMapping("/jobs")
    synchronized AjaxResult<List<RecordingClient.Job>> jobs(@RequestAttribute("onvifActor") String actor) {
        var f = resolve(actor, false);
        return AjaxResult.success(recording.jobs(f.camera(), f.auth()));
    }

    @PostMapping("/jobs/state")
    synchronized AjaxResult<RecordingClient.JobState> state(@RequestAttribute("onvifActor") String actor,
        @RequestBody OnvifDeviceRecording.JobQuery query) {
        var f = resolve(actor, false);
        return AjaxResult.success(recording.state(f.camera(), new OnvifDeviceRecording.JobQuery(f.auth(), query.job())));
    }

    @PutMapping("/jobs/mode")
    synchronized AjaxResult<RecordingClient.JobState> mode(@RequestAttribute("onvifActor") String actor,
        @RequestBody OnvifDeviceRecording.JobAction request) {
        var f = resolve(actor, false);
        return AjaxResult.success(recording.mode(f.camera(),
            new OnvifDeviceRecording.JobAction(f.auth(), request.job(), request.mode())));
    }

    @PostMapping("/search")
    synchronized AjaxResult<List<RecordingClient.Coverage>> search(@RequestAttribute("onvifActor") String actor,
        @RequestBody OnvifDeviceRecording.Query request) {
        var f = resolve(actor, false);
        return AjaxResult.success(recording.search(f.camera(),
            new OnvifDeviceRecording.Query(f.auth(), request.from(), request.to())));
    }

    @PostMapping("/playback")
    synchronized AjaxResult<OnvifMedia.Preview> play(@RequestAttribute("onvifActor") String actor,
        @RequestBody OnvifDeviceRecording.Playback request) {
        var f = resolve(actor, false);
        releasePlayback();
        OnvifMedia.Preview preview;
        try {
            preview = recording.play(f.camera(),
                new OnvifDeviceRecording.Playback(f.auth(), request.from(), request.to(), request.recordingToken()),
                actor, f.replay(), () -> publishArchive(f));
        } catch (RuntimeException failure) {
            closeArchive(f);
            throw failure;
        }
        try {
            if (!f.session().equals(lab.ownedFixtureSession(actor)))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ONVIF Lab 已切换会话");
        } catch (RuntimeException changed) {
            try { media.stop(f.camera().id(), preview.stream(), actor); }
            finally { closeArchive(f); }
            throw changed;
        }
        playback = preview.stream();
        return AjaxResult.success(preview);
    }

    @DeleteMapping("/playback/{stream}")
    synchronized AjaxResult<Void> stop(@RequestAttribute("onvifActor") String actor, @PathVariable String stream) {
        resolve(actor, false);
        if (!stream.equals(playback)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Lab 回放不存在");
        releasePlayback();
        return AjaxResult.success();
    }

    private Fixture resolve(String actor, boolean create) {
        var session = lab.ownedFixtureSession(actor);
        if (fixture != null && (!session.equals(fixture.session()) || !fixture.process().isAlive()
            || System.currentTimeMillis() >= expires)) cleanup();
        if (fixture == null) {
            if (!create) throw new ResponseStatusException(HttpStatus.CONFLICT, "请先检查 Lab 录像能力");
            fixture = launch(actor, session);
        }
        expires = System.currentTimeMillis() + Duration.ofMinutes(10).toMillis();
        return fixture;
    }

    private Fixture launch(String actor, String session) {
        if (directory.isBlank() || jar.isBlank() || rtspPort < 1 || rtspPort > 65535 || rtmpPort < 1 || rtmpPort > 65535)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lab 尚未配置设备录像共享目录");
        var root = Path.of(directory);
        if (!root.isAbsolute() || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(root))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lab 设备录像目录不可用");
        var token = UUID.randomUUID().toString().replace("-", "");
        var replay = URI.create("rtsp://127.0.0.1:" + rtspPort + "/" + APP + "/" + token);
        var auth = new OnvifSoap.Credentials("archive-check", UUID.randomUUID().toString());
        Path work = null;
        Process child = null;
        try {
            work = Files.createDirectory(root.resolve(token));
            var command = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx128m",
                "-XX:ActiveProcessorCount=2", "-jar", jar, "--bind", "127.0.0.1", "--http-port", "0",
                "--discovery-port", "0", "--username", auth.username(), "--main-rtsp", replay.toString(),
                "--sub-rtsp", replay.toString(), "--replay-rtsp", replay.toString(), "--record-directory", work.toString());
            command.environment().clear();
            command.environment().put("PATH", "/usr/local/bin:/usr/bin:/bin");
            command.environment().put("ONVIF_LAB_PASSWORD", auth.password());
            command.redirectError(ProcessBuilder.Redirect.DISCARD);
            child = command.start();
            var process = child;
            var ready = new CompletableFuture<String>();
            var reader = new Thread(() -> readReady(process, ready), "onvif-lab-archive-output");
            reader.setDaemon(true);
            reader.start();
            var endpoint = ready.get(5, TimeUnit.SECONDS);
            if (!session.equals(lab.ownedFixtureSession(actor)))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ONVIF Lab 已切换会话");
            return new Fixture(actor, session, token, child, work, new OnvifRegistry.Camera(
                "lab-archive-" + token, "ONVIF Lab 设备录像", node, endpoint), auth, replay);
        } catch (Exception error) {
            kill(child);
            delete(work);
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            if (error instanceof ResponseStatusException rejected) throw rejected;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法启动 Lab 设备录像模拟");
        }
    }

    private static void readReady(Process process, CompletableFuture<String> ready) {
        try (var output = process.inputReader()) {
            String line;
            while ((line = output.readLine()) != null) {
                if (ready.isDone() || line.length() > 4096 || !line.startsWith("{")) continue;
                var message = JSON.parseObject(line);
                var address = message.getString("endpoint");
                if ("ready".equals(message.getString("event")) && address != null
                    && address.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/onvif/device_service"))
                    ready.complete(address);
            }
        } catch (IOException | RuntimeException error) { ready.completeExceptionally(error); }
        ready.completeExceptionally(new IOException("ONVIF fixture exited"));
    }

    private void releasePlayback() {
        if (playback == null) return;
        recording.stopPlayback(fixture.camera().id(), playback, fixture.actor());
        playback = null;
        closeArchive(fixture);
    }

    private void publishArchive(Fixture f) {
        Path file = f.directory().resolve("onvif-device-archive.mp4");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Lab 设备归档文件未完成");
        try {
            var command = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-re", "-stream_loop", "-1",
                "-i", file.toString(), "-an", "-c:v", "copy", "-f", "flv",
                "rtmp://127.0.0.1:" + rtmpPort + "/" + APP + "/" + f.token());
            command.environment().clear();
            command.environment().put("PATH", "/usr/local/bin:/usr/bin:/bin");
            command.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            command.redirectError(ProcessBuilder.Redirect.DISCARD);
            publisher = command.start();
            for (int attempt = 0; attempt < 30 && publisher.isAlive(); attempt++) {
                if (media.labArchiveOnline(node, APP, f.token())) return;
                Thread.sleep(150);
            }
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法启动 Lab 归档回放进程");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lab 归档回放已中断");
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Lab 归档源未注册到回环媒体节点");
    }

    private void closeArchive(Fixture f) {
        kill(publisher);
        publisher = null;
        try { media.closeLabArchive(node, APP, f.token()); }
        catch (RuntimeException ignored) { /* The fixture publisher has already been stopped. */ }
    }

    @Scheduled(fixedDelay = 15_000)
    synchronized void expire() {
        if (fixture == null) return;
        try {
            if (System.currentTimeMillis() < expires && fixture.process().isAlive()
                && fixture.session().equals(lab.ownedFixtureSession(fixture.actor()))) return;
        } catch (ResponseStatusException stopped) { /* The parent Lab or owner is no longer active. */ }
        cleanup();
    }

    @PreDestroy
    synchronized void cleanup() {
        if (fixture == null) return;
        try { releasePlayback(); }
        catch (RuntimeException failure) { /* Built-in media lease expiry is the fallback. */ }
        playback = null;
        kill(fixture.process());
        delete(fixture.directory());
        fixture = null;
    }

    private static void kill(Process child) {
        if (child == null) return;
        child.descendants().forEach(ProcessHandle::destroy);
        child.destroy();
        try {
            if (!child.waitFor(1, TimeUnit.SECONDS)) child.destroyForcibly();
        } catch (InterruptedException interrupted) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static void delete(Path folder) {
        if (folder == null) return;
        try (var files = Files.list(folder)) {
            for (var file : files.toList()) Files.deleteIfExists(file);
            Files.deleteIfExists(folder);
        } catch (IOException ignored) { /* The deployment's temporary directory cleanup is the fallback. */ }
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }
}
