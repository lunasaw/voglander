package io.github.lunasaw.voglander.web.api.onvif;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSource;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.RecordingClient;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeArchiveSource;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import java.util.Map;
import java.util.UUID;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Opt-in Profile G archive bridge; never exposes the device URL or credentials upstream. */
@Slf4j
@Component
@ConditionalOnProperty(name="voglander.onvif.cascade-archive.enabled",havingValue="true")
class OnvifCascadeArchiveSource implements CascadeArchiveSource {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RegionalMediaAdmissions regional;
    private static final String APP="onvif-cascade-archive";
    private static final int MAX_SESSIONS = 4;
    private final Semaphore slots = new Semaphore(MAX_SESSIONS);
    @Value("${voglander.onvif.cascade-archive.control-enabled:false}")
    private boolean controlEnabled;
    private final Set<ProfileGArchiveControl> controls = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor controlIo = new ThreadPoolExecutor(MAX_SESSIONS, MAX_SESSIONS, 30,
        TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_SESSIONS), new CustomizableThreadFactory("profile-g-control-"));
    private final OnvifRegistry devices;
    private final OnvifNetwork network;
    private final OnvifMedia media;
    private final OnvifSoap soap;
    private final OnvifCredentialBook credentials;
    private final Path worker;
    private final int localRtmpPort;
    private final OnvifClient client = new OnvifClient(Duration.ofSeconds(3));

    OnvifCascadeArchiveSource(OnvifRegistry devices, OnvifNetwork network, OnvifMedia media,
        OnvifSoap soap, OnvifCredentialBook credentials,
        @Value("${voglander.onvif.cascade-archive.worker}") String path,
        @Value("${voglander.onvif.cascade-archive.local-rtmp-port:1935}") int localRtmpPort) {
        this.devices=devices; this.network=network; this.media=media; this.soap=soap; this.credentials=credentials;
        this.worker=Path.of(path).normalize();
        if (!worker.isAbsolute() || !Files.isRegularFile(worker) || !Files.isReadable(worker)
            || localRtmpPort<1024 || localRtmpPort>65535)
            throw new IllegalArgumentException("Profile G archive worker or local node config is invalid");
        this.localRtmpPort=localRtmpPort;
        controlIo.allowCoreThreadTimeOut(true);
    }

    @PreDestroy
    void stopControls() {
        try {
            controls.forEach(handle -> {
                try { handle.run(); }
                catch (RuntimeException ex) { log.warn("Profile G release failed during shutdown ({})", ex.getClass().getSimpleName()); }
            });
        } finally {
            controlIo.shutdownNow();
            try {
                if (!controlIo.awaitTermination(3, TimeUnit.SECONDS))
                    throw new IllegalStateException("Profile G control workers did not stop");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override public boolean supports(Integer deviceType) {
        return Integer.valueOf(DeviceAgreementEnum.ONVIF_IPC.getType()).equals(deviceType);
    }

    @Override public List<Window> catalog(CascadeChannelDTO channel, Instant from, Instant to) {
        OnvifDeviceRecording.validateWindow(from, to);
        try {
            var s=session(channel);
            return coverage(s,from,to).stream().limit(64)
                .map(c -> new Window(c.earliest().isAfter(from) ? c.earliest() : from,
                                     c.latest().isBefore(to) ? c.latest() : to)).distinct().toList();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt(); throw unavailable();
        } catch (Exception ex) {
            throw unavailable();
        }
    }

    ManagedSource.Input replayInput(CascadeChannelDTO channel, Instant from, Instant to) {
        OnvifDeviceRecording.validateWindow(from, to);
        if (Duration.between(from, to).compareTo(Duration.ofHours(1)) > 0) throw unavailable();
        try {
            var enrolled = session(channel);
            var auth = enrolled.auth();
            return new ManagedSource.Input(replayAddress(enrolled, from, to), auth == null ? "" : auth.username(),
                auth == null ? "" : auth.password(), from, to);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (Exception ex) {
            throw unavailable();
        }
    }

    private URI replayAddress(Session enrolled, Instant from, Instant to) throws Exception {
        var covers=coverage(enrolled,from,to).stream()
            .filter(c -> !c.earliest().isAfter(from) && !c.latest().isBefore(to))
            .map(RecordingClient.Coverage::token).distinct().toList();
        if (covers.size()!=1) throw unavailable();
        URI replay=enrolled.replay();
        return network.rtsp(enrolled.endpoint(), new RecordingClient(client,replay,replay)
            .replayUri(covers.get(0),enrolled.auth()).toASCIIString());
    }

    @Override public CascadeLiveSource.Stream acquire(CascadeChannelDTO channel, Instant from, Instant to) {
        OnvifDeviceRecording.validateWindow(from, to);
        if (Duration.between(from,to).compareTo(Duration.ofHours(1))>0 || !slots.tryAcquire())
            throw unavailable();
        var permit = new AtomicBoolean(false);
        Runnable recycle=() -> { if (permit.compareAndSet(false,true)) slots.release(); };
        List<Process> children=List.of();
        String id=UUID.randomUUID().toString().replace("-","");
        Session enrolled=null;
        MediaNodeDTO node = null;
        RegionalMediaAdmissions.Claim claim = null;
        try {
            enrolled=session(channel);
            if (regional != null && regional.governed(channel.getLocalDeviceId())) {
                claim = regional.reserve("archive:" + id, channel.getLocalDeviceId(),
                    Set.of(Operation.ONVIF_PULL, Operation.GB_SEND));
                node = claim.node();
            } else {
                node = media.node(enrolled.camera().node());
            }
            URI address = replayAddress(enrolled, from, to);
            var settings=Map.of("uri",address.toASCIIString(),"from",from.toString(),"to",to.toString(),
                "username",enrolled.auth()==null ? "" : enrolled.auth().username(),
                "password",enrolled.auth()==null ? "" : enrolled.auth().password());
            String publish=publishTarget(node, claim != null, id);
            var bridge = new ProcessBuilder("python3", worker.toString());
            if (controlEnabled) bridge.command().add("--control-stdio-v1");
            else bridge.redirectError(ProcessBuilder.Redirect.DISCARD);
            children=ProcessBuilder.startPipeline(List.of(
                bridge,
                new ProcessBuilder("ffmpeg","-nostdin","-v","error","-f","flv","-probesize","2048",
                    "-analyzeduration","300000","-i","pipe:0","-c","copy","-f","flv",publish)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD)));
            boolean negotiated = ProfileGArchiveControl.initialize(children.get(0), JSON.toJSONBytes(settings), controlEnabled);
            var deadline=System.nanoTime()+Duration.ofSeconds(8).toNanos();
            while (System.nanoTime()<deadline && children.stream().allMatch(Process::isAlive)) {
                if (media.sourceOnline(node,APP,id)) {
                    final var processes=children;
                    final MediaNodeDTO pinned = node;
                    final RegionalMediaAdmissions.Claim pinnedClaim = claim;
                    if (claim != null) regional.activate(claim);
                    var closed=new AtomicBoolean(false);
                    Runnable release=() -> {
                        if (!closed.compareAndSet(false,true)) return;
                        try { stop(processes); }
                        finally {
                            try { media.closeArchiveOnNode(pinned,APP,id); }
                            catch (RuntimeException ignored) { /* Disconnect still closes the publisher. */ }
                            finally {
                                recycle.run();
                                if (pinnedClaim != null) regional.release(pinnedClaim);
                            }
                        }
                    };
                    if (negotiated && ProfileGArchiveControl.supported(processes.get(0))) {
                        var handle = new ProfileGArchiveControl(processes, Duration.between(from, to).toSeconds(),
                            release, controlIo);
                        controls.add(handle);
                        for (Process child : processes) child.onExit().thenRun(() -> {
                            try { handle.run(); }
                            finally { controls.remove(handle); }
                        });
                        return new CascadeLiveSource.Stream(node.getHost(), node.getSecret(), OnvifMedia.VHOST, APP, id, handle);
                    }
                    processes.get(1).onExit().thenRun(release);
                    return new CascadeLiveSource.Stream(node.getHost(), node.getSecret(),
                        OnvifMedia.VHOST, APP, id, release);
                }
                Thread.sleep(100);
            }
            throw unavailable();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cleanupFailed(children,node,id,recycle,claim);
            throw unavailable();
        } catch (Exception ex) {
            cleanupFailed(children,node,id,recycle,claim);
            throw unavailable();
        }
    }

    private String publishTarget(MediaNodeDTO node, boolean governed, String id) {
        URI control = URI.create(node.getHost().contains("://") ? node.getHost() : "http://" + node.getHost());
        String host = control.getHost();
        if (!governed) {
            if (!"127.0.0.1".equals(host)) throw unavailable();
            return "rtmp://127.0.0.1:" + localRtmpPort + "/" + APP + "/" + id;
        }
        // The node is chosen by policy, never by an offered media URL. Publishing
        // to a remote approved node requires its operator-specified RTMP ingress.
        Integer port = node.getExtend() == null || node.getExtend().isBlank()
            ? null : JSON.parseObject(node.getExtend()).getInteger("rtmpPublishPort");
        if (port == null && "127.0.0.1".equals(host)) port = localRtmpPort;
        if (host == null || port == null || port < 1024 || port > 65535) throw unavailable();
        return "rtmp://" + host + ":" + port + "/" + APP + "/" + id;
    }

    private void cleanupFailed(List<Process> children, MediaNodeDTO node, String id, Runnable recycle,
        RegionalMediaAdmissions.Claim claim) {
        try {
            stop(children);
            if (node!=null && !children.isEmpty()) {
                try { media.closeArchiveOnNode(node, APP, id); }
                catch (RuntimeException ignored) { /* Close on disconnect as a fallback. */ }
            }
        } finally {
            recycle.run();
            if (claim != null) regional.release(claim);
        }
    }

    private static void stop(List<Process> children) {
        // Stop the RTSP worker first so it can send TEARDOWN and close the pipe normally.
        for (Process child : children) {
            child.destroy();
            try {
                if (!child.waitFor(2,TimeUnit.SECONDS)) child.destroyForcibly();
            } catch (InterruptedException ex) {
                child.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Session(OnvifRegistry.Camera camera, URI endpoint, URI search, URI replay,
                           OnvifClient.Credentials auth) {}

    private Session session(CascadeChannelDTO channel) throws Exception {
        var camera = devices.cascadeCamera(channel.getLocalDeviceId(), channel.getLocalChannelId());
        URI endpoint=network.device(camera.address());
        var trust=credentials.trust(camera);
        if (trust==null || trust.manufacturer().isBlank() || trust.serial().isBlank()) throw unavailable();
        var rule=credentials.match(trust,endpoint).orElse(null);
        var auth=rule==null ? null : credentials.credentials(rule.id(),camera.node(),endpoint,trust.manufacturer());
        var live=soap.inspect(endpoint,auth);
        if (!trust.manufacturer().equals(OnvifCredentialPolicy.vendor(live.manufacturer()))
            || !trust.serial().equals(live.serial()==null?"":live.serial().strip())) throw unavailable();
        var login=auth==null ? null : new OnvifClient.Credentials(auth.username(),auth.password());
        var services=client.services(endpoint,login);
        URI search=services.get(RecordingClient.SEARCH_SERVICE);
        URI replay=services.get(RecordingClient.REPLAY_SERVICE);
        if (search==null || replay==null) throw unavailable();
        return new Session(camera,endpoint,network.media(endpoint,search.toASCIIString()),
            network.media(endpoint,replay.toASCIIString()),login);
    }

    private List<RecordingClient.Coverage> coverage(Session s, Instant from, Instant to) throws Exception {
        var rows=new RecordingClient(client,s.search(),s.replay()).search(s.search(),from,to,s.auth());
        return rows.stream().filter(r -> r.earliest().isBefore(to) && from.isBefore(r.latest())).toList();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("ONVIF archive unavailable");
    }
}
