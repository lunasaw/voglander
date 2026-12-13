package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Lab-only cloud capture; scopes recordings by owner, simulator session and lane, never by device-table ID. */
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
@Component
class OnvifLabCloudRecorder {
    private static final Duration MAX_RUN = Duration.ofMinutes(2);
    private final ObjectProvider<CloudRecordingService> provider;
    private final Map<String, Instant> deadlines = new ConcurrentHashMap<>();

    OnvifLabCloudRecorder(ObjectProvider<CloudRecordingService> provider) {
        this.provider = provider;
    }

    CloudRecordingService optional() { return provider.getIfAvailable(); }

    CloudRecordingService required() {
        var archive = optional();
        if (archive == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "站点未启用云端录像");
        return archive;
    }

    synchronized void start(String stream, URI source) throws IOException, InterruptedException {
        var service = required();
        if (!service.onvifIsRecording(stream)) service.startOnvif(stream, source.toASCIIString());
        // Retrying start does not renew a lab run indefinitely.
        deadlines.putIfAbsent(stream, Instant.now().plus(MAX_RUN));
    }

    synchronized void stop(String stream) throws IOException, InterruptedException {
        required().stopOnvif(stream);
        deadlines.remove(stream);
    }

    synchronized void stopSession(String actor, String session) {
        if (actor == null || session == null || optional() == null) return;
        close(stream(actor, session, false));
        close(stream(actor, session, true));
    }

    @Scheduled(fixedDelay = 10_000)
    synchronized void stopExpired() {
        var now = Instant.now();
        deadlines.forEach((stream, deadline) -> {
            if (!deadline.isAfter(now)) close(stream);
        });
    }

    private void close(String stream) {
        try {
            stop(stream);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException error) {
            // Never log an upstream RTSP URI or media-node API credential. An active entry stays scheduled for retry.
            LoggerFactory.getLogger(getClass()).warn("ONVIF Lab cloud recorder cleanup not confirmed");
        }
    }

    static String stream(String actor, String session, boolean substream) {
        try {
            byte[] input = (actor + "\n" + session + "\n" + (substream ? "sub" : "main")).getBytes(StandardCharsets.UTF_8);
            return "onvif_lab_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input), 0, 16);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
