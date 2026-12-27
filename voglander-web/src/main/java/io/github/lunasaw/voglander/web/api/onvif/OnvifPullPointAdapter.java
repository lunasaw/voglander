package io.github.lunasaw.voglander.web.api.onvif;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint;

/**
 * Transport adapter for approved system subscriptions. Temporary operator sessions keep their separate
 * client, limits, lifecycle and mapping. This class does not own a database transaction or an HTTP route.
 */
@Component
final class OnvifPullPointAdapter implements OnvifPullPoint {
    private static final String TOPICS = DeviceEventCanonicalCodec.ONVIF_TOPICS_NAMESPACE;
    private static final String CELL = DeviceEventCanonicalCodec.ONVIF_TOPIC_CELL_MOTION;
    private static final String VIDEO = DeviceEventCanonicalCodec.ONVIF_TOPIC_VIDEO_SOURCE_MOTION;
    private static final Pattern AUTH_QUERY = Pattern.compile(
        "(?i)(?:^|[&;])(?:user(?:name)?|p(?:wd|ass(?:word)?(?:text|digest)?)|(?:access[_-]?|refresh[_-]?|auth[_-]?)?"
            + "token|(?:x[_-]?)?api[_-]?key|(?:client[_-]?)?secret|authorization|credential)\\s*=");

    private final OnvifRegistry cameras;
    private final OnvifNetwork network;
    private final OnvifSoap soap;
    private final OnvifCredentialBook credentials;
    private final OnvifPresence presence;
    private final EventRegistrationIdentityManager registry;
    private final OnvifClient sdk = new OnvifClient(Duration.ofSeconds(8));

    OnvifPullPointAdapter(OnvifRegistry cameras, OnvifNetwork network, OnvifSoap soap,
                          OnvifCredentialBook credentials, OnvifPresence presence,
                          EventRegistrationIdentityManager registry) {
        this.cameras = cameras;
        this.network = network;
        this.soap = soap;
        this.credentials = credentials;
        this.presence = presence;
        this.registry = registry;
    }

    @Override
    public Session open(Target target) throws IOException, InterruptedException {
        var camera = cameras.get(target.cameraId());
        if (camera.offlineExample() || !target.cameraId().equals(camera.id()) || !credentials.available()) {
            throw unavailable();
        }
        URI endpoint = checked(network.device(camera.address()));
        var trust = credentials.trust(camera);
        if (trust == null || !camera.id().equals(trust.cameraId()) || !camera.node().equals(trust.node())
                || !camera.address().equals(trust.endpoint()) || trust.serial() == null || trust.serial().isBlank()
                || trust.manufacturer() == null || trust.manufacturer().isBlank()) {
            throw unavailable();
        }
        var rule = credentials.match(trust, endpoint).orElseThrow(OnvifPullPointAdapter::unavailable);
        var binding = new Binding(target, camera, endpoint, trust, rule.id());
        presence.watch(binding.observation);
        try {
            var identity = soap.identity(endpoint, binding.credential());
            if (!trust.manufacturer().equals(OnvifCredentialPolicy.vendor(identity.manufacturer()))
                    || identity.serial() == null || !trust.serial().equals(identity.serial().strip())) {
                throw unavailable();
            }
            var advertised = sdk.services(endpoint, binding.auth()).get(EventClient.SERVICE);
            if (advertised == null) throw unavailable();
            return new BoundSession(binding, sameOrigin(endpoint, advertised));
        } catch (IOException | InterruptedException | RuntimeException failure) {
            presence.unwatch(binding.observation);
            throw failure;
        }
    }

    private static IOException unavailable() {
        return new IOException("ONVIF registered identity or capability unavailable");
    }

    private URI sameOrigin(URI device, URI address) throws IOException {
        URI vetted = checked(network.media(device, address.toString()));
        if (!device.getScheme().equals(vetted.getScheme()) || port(device) != port(vetted)) {
            throw unavailable();
        }
        return vetted;
    }

    private static URI checked(URI address) throws IOException {
        if (address.getQuery() != null && AUTH_QUERY.matcher(address.getQuery()).find()) throw unavailable();
        return address;
    }

    private static int port(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80;
    }

    /** Only trusted references survive a call. Reload credentials and verify the target before each operation. */
    private final class Binding {
        final Target target;
        final OnvifRegistry.Camera camera;
        final URI device;
        final OnvifCredentialBook.Trust trust;
        volatile OnvifPresence.Observation observation;
        final String rule;

        Binding(Target target, OnvifRegistry.Camera camera, URI device, OnvifCredentialBook.Trust trust, String rule) {
            this.target = target;
            this.camera = camera;
            this.device = device;
            this.trust = trust;
            this.observation = new OnvifPresence.Observation(camera);
            this.rule = rule;
        }

        OnvifRegistry.Camera currentCamera() throws IOException {
            var current = cameras.get(target.cameraId());
            if (current.offlineExample() || !camera.id().equals(current.id())
                    || !camera.address().equals(current.address()) || !camera.node().equals(current.node())) {
                throw unavailable();
            }
            return current;
        }

        OnvifSoap.Credentials credential() throws IOException {
            var current = currentCamera();
            if (!credentials.available() || !device.equals(network.device(current.address()))
                    || !trust.equals(credentials.trust(current))
                    || credentials.match(trust, device).filter(r -> Objects.equals(rule, r.id())).isEmpty()
                    || !registry.matchesOnvifEndpoint(target.deviceId(), target.registrationId(), target.authVersion(),
                        current.node(), current.address())) {
                throw unavailable();
            }
            return credentials.credentials(rule, current.node(), device, trust.manufacturer());
        }

        OnvifClient.Credentials auth() throws IOException {
            var resolved = credential();
            return new OnvifClient.Credentials(resolved.username(), resolved.password());
        }
    }

    private final class BoundSession implements Session {
        private final Binding binding;
        private final URI endpoint;
        private final EventClient client;
        private String cameraName;
        private EventClient.EventProperties properties;
        private EventClient.Subscription active;
        private boolean synchronizedOnce;
        private boolean closed;

        private BoundSession(Binding binding, URI endpoint) {
            this.binding = binding;
            this.endpoint = endpoint;
            this.client = new EventClient(sdk, endpoint);
            this.cameraName = binding.camera.name();
        }

        @Override public DeviceEventGapReasonEnum interruption() {
            return binding.observation.interruption();
        }

        @Override public String cameraName() {
            return cameraName;
        }

        @Override public int capabilities() throws IOException, InterruptedException {
            if (closed || properties != null) throw unavailable();
            properties = client.getEventProperties(binding.auth());
            return (properties.supports(TOPICS, CELL) ? 1 : 0) | (properties.supports(TOPICS, VIDEO) ? 2 : 0);
        }

        @Override public Lifetime subscribe(Duration duration) throws IOException, InterruptedException {
            if (closed || properties == null || active != null) throw unavailable();
            List<String> filter = new ArrayList<>();
            if (binding.target.cellMotion() != null) filter.add(CELL);
            if (binding.target.motionAlarm() != null) filter.add(VIDEO);
            if (filter.stream().anyMatch(topic -> !properties.supports(TOPICS, topic))) throw unavailable();
            var created = client.subscribe(duration, filter, null, binding.auth());
            sameOrigin(endpoint, created.endpoint());
            active = created;
            return new Lifetime(active.currentTime(), active.terminationTime());
        }

        private OnvifClient.Credentials checkedAuth() throws IOException {
            if (closed || active == null) throw unavailable();
            sameOrigin(endpoint, active.endpoint());
            return binding.auth();
        }

        @Override public void synchronize() throws IOException, InterruptedException {
            // Initial synchronization belongs to open(). A later property gap reuses the remote
            // PullPoint, but probes already in flight must stay with the previous observation.
            if (synchronizedOnce) {
                var next = new OnvifPresence.Observation(binding.camera);
                if (presence.replaceAfterGap(binding.observation, next)) binding.observation = next;
            }
            client.setSynchronizationPoint(active, checkedAuth());
            synchronizedOnce = true;
        }

        @Override public Batch pull(Duration wait, int limit) throws IOException, InterruptedException {
            EventClient.LosslessPullResult result;
            try {
                result = client.pullLosslessV1(active, wait, limit, checkedAuth());
            } catch (EventClient.InputException invalid) {
                throw new RejectedBatch(diagnostic(invalid.code()));
            } catch (IOException failure) {
                // The JDK HTTP transport may wrap the bounded body subscriber's typed failure.
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    if (cause instanceof OnvifClient.ResponseTooLargeException) {
                        throw new RejectedBatch(DeviceEventDiagnosticCode.OVERSIZE);
                    }
                }
                throw failure;
            }
            var notices = new ArrayList<Notice>();
            for (var input : result.notifications()) {
                // Resolution, including the narrow tns1 fallback, uses only this session's own confirmed paths.
                var topic = properties.resolve(input.topic());
                notices.add(new Notice(topic.namespaceUri(), topic.localPath(), input.propertyOperation(),
                    input.utc(), pairs(input.source()), pairs(input.key()), pairs(input.data())));
            }
            // A rename can occur during a long pull. Snapshot the current name once for the received batch.
            if (!notices.isEmpty()) cameraName = binding.currentCamera().name();
            return new Batch(new Lifetime(result.currentTime(), result.terminationTime()), notices,
                result.rejections().stream().map(r -> diagnostic(r.code())).toList());
        }

        @Override public Lifetime renew(Duration duration) throws IOException, InterruptedException {
            active = client.renew(active, duration, checkedAuth());
            return new Lifetime(active.currentTime(), active.terminationTime());
        }

        @Override public void close() throws IOException, InterruptedException {
            presence.unwatch(binding.observation);
            try {
                if (!closed && active != null) client.unsubscribe(active, checkedAuth());
            } finally {
                closed = true;
                properties = null;
                active = null;
            }
        }
    }

    private static List<NameValuePair> pairs(List<EventClient.SimpleItem> items) {
        return items.stream().map(item -> new NameValuePair(item.name(), item.value())).toList();
    }

    private static DeviceEventDiagnosticCode diagnostic(String code) {
        return switch (code) {
            case "OVERSIZE" -> DeviceEventDiagnosticCode.OVERSIZE;
            case "SOURCE_DRIFT" -> DeviceEventDiagnosticCode.SOURCE_DRIFT;
            default -> DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE;
        };
    }
}
