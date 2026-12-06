package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.RecordingClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** The browser supplies an enrolled device id, never a SOAP endpoint or a replay URL. */
@Component
public class OnvifDeviceRecording {
    private static final Duration MAX_WINDOW = Duration.ofDays(31);
    private static final String SEARCH = RecordingClient.SEARCH_SERVICE;
    private static final String RECORDING = RecordingClient.RECORDING_SERVICE;
    private static final String REPLAY = RecordingClient.REPLAY_SERVICE;
    private final OnvifNetwork network;
    private final OnvifRegistry registry;
    private final OnvifMedia media;
    private final OnvifClient client = new OnvifClient(Duration.ofSeconds(10));

    record Capabilities(boolean recording, boolean search, boolean replay) {}
    record Query(OnvifSoap.Credentials credentials, Instant from, Instant to) {}
    record Playback(OnvifSoap.Credentials credentials, Instant from, Instant to, String recordingToken) {}
    record JobQuery(OnvifSoap.Credentials credentials, String job) {}
    record JobAction(OnvifSoap.Credentials credentials, String job, RecordingClient.Mode mode) {}
    private record Session(OnvifRegistry.Camera camera, URI device, Map<String, URI> services,
                           OnvifClient.Credentials auth) {}

    OnvifDeviceRecording(OnvifNetwork network, OnvifRegistry registry, OnvifMedia media) {
        this.network = network;
        this.registry = registry;
        this.media = media;
    }

    Capabilities capabilities(String id, OnvifSoap.Credentials auth) {
        return capabilities(registry.get(id), auth);
    }

    Capabilities capabilities(OnvifRegistry.Camera camera, OnvifSoap.Credentials auth) {
        return invoke(() -> {
            var services = session(camera, auth).services();
            return new Capabilities(services.containsKey(RECORDING), services.containsKey(SEARCH), services.containsKey(REPLAY));
        });
    }

    List<RecordingClient.Coverage> search(String id, Query query) {
        return search(registry.get(id), query);
    }

    List<RecordingClient.Coverage> search(OnvifRegistry.Camera camera, Query query) {
        validateWindow(query.from(), query.to());
        return invoke(() -> search(session(camera, query.credentials()), query.from(), query.to()));
    }

    OnvifMedia.Preview play(String id, Playback input, String actor) {
        return play(registry.get(id), input, actor, null, () -> {});
    }

    OnvifMedia.Preview play(OnvifRegistry.Camera camera, Playback input, String actor,
                            URI expectedLabReplay, Runnable loadLabArchive) {
        validateWindow(input.from(), input.to());
        if (input.recordingToken() == null || input.recordingToken().isBlank() || input.recordingToken().length() > 256)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择设备录像");
        return invoke(() -> {
            var session = session(camera, input.credentials());
            var matching = search(session, input.from(), input.to()).stream()
                .anyMatch(clip -> input.recordingToken().equals(clip.token()));
            if (!matching) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "此时间段未找到所选录像");
            var replay = endpoint(session, REPLAY);
            var recording = new RecordingClient(client, replay, replay);
            URI uri = network.rtsp(session.device(), recording.replayUri(input.recordingToken(), session.auth()).toASCIIString());
            if (expectedLabReplay != null) {
                if (!expectedLabReplay.equals(uri))
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Lab 回放地址与本次归档不一致");
                loadLabArchive.run();
            }
            return media.start(session.camera(), uri, expectedLabReplay == null ? input.credentials() : null, actor);
        });
    }

    void stopPlayback(String id, String stream, String actor) {
        if (stream == null || !stream.matches("[0-9a-f]{32}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的录像回放编号");
        media.stop(id, stream, actor);
    }

    List<RecordingClient.Job> jobs(String id, OnvifSoap.Credentials auth) {
        return jobs(registry.get(id), auth);
    }

    List<RecordingClient.Job> jobs(OnvifRegistry.Camera camera, OnvifSoap.Credentials auth) {
        return invoke(() -> {
            var session = session(camera, auth);
            return jobClient(session).jobs(session.auth());
        });
    }

    RecordingClient.JobState state(String id, JobQuery query) {
        return state(registry.get(id), query);
    }

    RecordingClient.JobState state(OnvifRegistry.Camera camera, JobQuery query) {
        validateJobToken(query.job());
        return invoke(() -> {
            var session = session(camera, query.credentials());
            return jobClient(session).jobState(query.job(), session.auth());
        });
    }

    RecordingClient.JobState mode(String id, JobAction action) {
        return mode(registry.get(id), action);
    }

    RecordingClient.JobState mode(OnvifRegistry.Camera camera, JobAction action) {
        validateJobToken(action.job());
        if (action.mode() == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择设备录像任务及操作");
        return invoke(() -> {
            var session = session(camera, action.credentials());
            var jobClient = jobClient(session);
            if (jobClient.jobs(session.auth()).stream().noneMatch(job -> action.job().equals(job.token())))
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "设备没有此录像任务");
            jobClient.setJobMode(action.job(), action.mode(), session.auth());
            return jobClient.jobState(action.job(), session.auth());
        });
    }

    private static void validateJobToken(String job) {
        if (job == null || job.isBlank() || job.length() > 256)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择设备录像任务");
    }

    private RecordingClient jobClient(Session session) {
        var address = endpoint(session, RECORDING);
        return new RecordingClient(client, address, address);
    }

    private List<RecordingClient.Coverage> search(Session session, Instant from, Instant to)
            throws IOException, InterruptedException {
        var address = endpoint(session, SEARCH);
        return new RecordingClient(client, address, address).search(address, from, to, session.auth());
    }

    private Session session(OnvifRegistry.Camera camera, OnvifSoap.Credentials credentials) throws IOException, InterruptedException {
        var device = network.device(camera.address());
        var auth = credentials == null || credentials.username() == null || credentials.username().isBlank()
            ? null : new OnvifClient.Credentials(credentials.username(), credentials.password() == null ? "" : credentials.password());
        return new Session(camera, device, client.services(device, auth), auth);
    }

    private URI endpoint(Session session, String service) {
        var uri = session.services().get(service);
        if (uri == null)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备未声明所需的 ONVIF 录像服务");
        return network.media(session.device(), uri.toASCIIString());
    }

    static void validateWindow(Instant from, Instant to) {
        if (from == null || to == null || !from.isBefore(to) || Duration.between(from, to).compareTo(MAX_WINDOW) > 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有效的时间段，最长 31 天");
    }

    @FunctionalInterface private interface Operation<T> { T run() throws IOException, InterruptedException; }

    private static <T> T invoke(Operation<T> operation) {
        try {
            return operation.run();
        } catch (OnvifClient.OnvifException ex) {
            if (ex.status() == 401 || ex.status() == 403 || "Camera authentication denied".equals(ex.getMessage()))
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备拒绝认证，请检查账号、密码或设备时钟");
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "设备拒绝录像操作或未返回有效响应");
        } catch (HttpTimeoutException ex) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "等待设备录像响应超时");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "设备录像操作已中断");
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "设备录像服务不可用");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备录像参数无效");
        }
    }
}
