package io.github.lunasaw.voglander.service.vision.plugin.events;

import io.github.lunasaw.voglander.manager.manager.vision.VisionPluginEventManager;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader.validId;

/**
 * Internal adapter to the native task engine. The worker's claim token stays in the platform;
 * never serialize Claim to a plugin or accept it from a public endpoint.
 */
public final class VisionPluginRuntimeTask {
    public static final String TASK_TYPE = "VISION_PLUGIN";
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*(?:\\.[a-z][a-z0-9-]*)*");
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.-]+)?");
    private static final Pattern PROFILE = Pattern.compile("[a-z0-9][a-z0-9.-]{0,47}");
    private static final Pattern SHA = Pattern.compile("[a-f0-9]{64}");

    private final Clock clock;
    private final String site;
    private final PublishedCpuProfileLookup catalog;
    private final VisionPluginEventManager events;

    public VisionPluginRuntimeTask(DataSource source, Clock clock, String configuredSite, PublishedCpuProfileLookup catalog) {
        this(clock, configuredSite, catalog, new VisionPluginEventManager(Objects.requireNonNull(source)));
    }

    public VisionPluginRuntimeTask(Clock clock, String configuredSite, PublishedCpuProfileLookup catalog,
                                   VisionPluginEventManager events) {
        this.events = Objects.requireNonNull(events);
        this.clock = Objects.requireNonNull(clock);
        if (!validId(configuredSite)) throw new IllegalArgumentException("Invalid configured vision site");
        this.site = configuredSite;
        this.catalog = Objects.requireNonNull(catalog);
    }

    /** The trusted control plane may return only a published, verified CPU profile with this site's exact selection. */
    @FunctionalInterface
    public interface PublishedCpuProfileLookup {
        Optional<PublishedProfile> find(String site, String pluginId, String version, String profile, String detector);
    }

    public record PublishedProfile(String pluginId, String version, String bundleSha256, String profile, String detector, String accelerator) {
        public PublishedProfile {
            if (!match(NAME,pluginId,100) || !match(VERSION,version,100) || !match(SHA,bundleSha256,64)
                || !match(PROFILE,profile,48) || !match(NAME,detector,100) || !"CPU".equals(accelerator))
                throw new IllegalArgumentException("Invalid trust facts");
        }
    }

    public record Claim(String task, String execution, long attempt, String workerClaimToken) {
        public Claim {
            if (!validId(task) || task.length() > 64 || !validId(execution) || execution.length() > 64
                || attempt < 1 || !validId(workerClaimToken) || workerClaimToken.length() < 16)
                throw new IllegalArgumentException("Invalid platform claim");
        }
        @Override public String toString() { return "Claim[task=" + task + ", execution=" + execution + ", attempt=" + attempt + "]"; }
    }

    public static final class Denied extends RuntimeException {
        private Denied() { super("Native vision task authorization unavailable or no longer current"); }
    }

    /** Trusted scheduler/provisioning path only. Does not create or mutate the native task or launch a worker. */
    public void bind(long owner, String task, String pluginId, String version, String profile, String detector) throws SQLException {
        if (owner < 1 || !validId(task) || task.length() > 64 || !match(NAME,pluginId,100) || !match(VERSION,version,100)
            || !match(PROFILE,profile,48) || !match(NAME,detector,100)) throw new Denied();
        var approved = catalog.find(site, pluginId, version, profile, detector)
            .filter(v -> v.pluginId.equals(pluginId) && v.version.equals(version) && v.profile.equals(profile)
                && v.detector.equals(detector)).orElseThrow(Denied::new);
        var profileFacts = new VisionPluginEventManager.Profile(approved.pluginId, approved.version, approved.bundleSha256,
            approved.profile, approved.detector);
        events.bind(TASK_TYPE, site, owner, task, profileFacts, VisionPluginRuntimeTask::validatePin, Denied::new);
    }

    private static void validatePin(VisionPluginEventManager.Profile pin) {
        new PublishedProfile(pin.plugin(), pin.version(), pin.bundle(), pin.profile(), pin.detector(), "CPU");
    }

    /** Single-site named personal-scope query; exact live native owner must still match the original pinned ownership. */
    public boolean mayRead(long owner, String task) throws SQLException {
        if (owner < 1 || !validId(task) || task.length() > 64) return false;
        return events.mayRead(TASK_TYPE, site, owner, task);
    }

    /** Called by a trusted in-process worker transport after sandbox output validation. */
    public VisionPluginEventCore.Receipt append(Claim claim, byte[] envelope) throws SQLException {
        try {
            var accepted = events.submit(TASK_TYPE, site, claim.task, claim.execution, claim.attempt, claim.workerClaimToken,
                clock, VisionPluginRuntimeTask::validatePin, detector -> {
                    var scope = new VisionPluginEventCore.Binding(site, claim.task, claim.execution, detector, claim.attempt);
                    return VisionPluginEventCore.parse(scope, envelope).acceptedEvent();
                }, Denied::new);
            return VisionPluginEventCore.receipt(accepted);
        } catch (VisionPluginEventManager.Rejection failure) {
            throw VisionPluginEventCore.rejected(failure);
        }
    }

    private static boolean match(Pattern pattern, String value, int length) {
        return value != null && value.length() <= length && pattern.matcher(value).matches();
    }
}
