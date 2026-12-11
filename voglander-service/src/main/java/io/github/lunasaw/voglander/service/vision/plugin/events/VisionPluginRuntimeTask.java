package io.github.lunasaw.voglander.service.vision.plugin.events;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore.query;
import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventCore.write;
import static io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader.validId;

/**
 * Internal adapter to the native task engine. The worker's claim token stays in the platform;
 * never serialize Claim to a plugin or accept it from a public endpoint.
 */
public final class VisionPluginRuntimeTask {
    public static final String TASK_TYPE = "VISION_PLUGIN";
    private static final long MAX_NATIVE_LEASE_MS = 300_000;
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*(?:\\.[a-z][a-z0-9-]*)*");
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.-]+)?");
    private static final Pattern PROFILE = Pattern.compile("[a-z0-9][a-z0-9.-]{0,47}");
    private static final Pattern SHA = Pattern.compile("[a-f0-9]{64}");

    private final DataSource source;
    private final Clock clock;
    private final String site;
    private final PublishedCpuProfileLookup catalog;
    private final VisionPluginEventCore events;

    public VisionPluginRuntimeTask(DataSource source, Clock clock, String configuredSite, PublishedCpuProfileLookup catalog) {
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
        if (!validId(configuredSite)) throw new IllegalArgumentException("Invalid configured vision site");
        this.site = configuredSite;
        this.catalog = Objects.requireNonNull(catalog);
        this.events = new VisionPluginEventCore(source, clock);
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
        events.transaction(conn -> {
            var nativeTask = nativeTask(conn, task, lock(conn));
            if (nativeTask == null || !matches(nativeTask, owner)
                || !("SCHEDULED".equals(nativeTask.state) || "RUNNING".equals(nativeTask.state))) throw new Denied();
            var pinned = pin(conn, task);
            if (pinned == null) write(conn, """
                INSERT INTO tb_vision_plugin_task_binding
                (site_key, task_id, owner_id, plugin_id, plugin_version, bundle_sha256, profile_id, detector)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, site, task, owner, approved.pluginId, approved.version, approved.bundleSha256, approved.profile, approved.detector);
            else if (pinned.owner != owner || !pinned.profile.equals(approved)) throw new Denied();
            return null;
        });
    }

    /** Single-site named personal-scope query; exact live native owner must still match the original pinned ownership. */
    public boolean mayRead(long owner, String task) throws SQLException {
        if (owner < 1 || !validId(task) || task.length() > 64) return false;
        try (var conn = source.getConnection(); var p = query(conn, """
            SELECT 1 FROM tb_vision_plugin_task_binding b JOIN tb_biz_task t ON t.task_id=b.task_id
            WHERE b.site_key=? AND t.organization_id=? AND b.task_id=? AND b.owner_id=?
              AND t.task_type=? AND t.owner_type='USER' AND t.owner_id=?
            """, site, site, task, owner, TASK_TYPE, Long.toString(owner)); var r = p.executeQuery()) {
            return r.next();
        }
    }

    /** Called by a trusted in-process worker transport after sandbox output validation. */
    public VisionPluginEventCore.Receipt append(Claim claim, byte[] envelope) throws SQLException {
        return events.transaction(conn -> {
            var locking = lock(conn);
            var task = nativeTask(conn, claim.task, locking);
            var pin = pin(conn, claim.task);
            if (pin == null || task == null || !matches(task, pin.owner) || !"RUNNING".equals(task.state)) throw new Denied();
            long lease = currentLease(conn, claim, task.schedule, locking);
            long now = clock.millis();
            if (lease <= now || lease - now > MAX_NATIVE_LEASE_MS) throw new Denied();
            var eventScope = new VisionPluginEventCore.Binding(site, claim.task, claim.execution, pin.profile.detector, claim.attempt);
            var parsed = VisionPluginEventCore.parse(eventScope, envelope);
            events.openLocked(conn, eventScope, lease, now);
            var receipt = events.appendLocked(conn, eventScope, parsed, now);
            // A task/lease owner cannot change while the two real native rows are locked. Re-read the current
            // lease and clock after the event & outbox inserts too: expiration while processing rolls everything back.
            long expiry = currentLease(conn, claim, task.schedule, locking);
            if (expiry != lease || expiry <= clock.millis()) throw new Denied();
            return receipt;
        });
    }

    private long currentLease(Connection conn, Claim claim, long schedule, String locking) throws SQLException {
        try (var p = query(conn, """
            SELECT schedule_version, state, attempt_count, claim_token, lease_until
            FROM tb_biz_task_execution WHERE execution_id=? AND task_id=?
            """ + locking, claim.execution, claim.task); var r = p.executeQuery()) {
            if (!r.next() || r.getLong(1) != schedule || !"RUNNING".equals(r.getString(2))
                || r.getLong(3) != claim.attempt || !sameToken(r.getString(4),claim.workerClaimToken)) throw new Denied();
            var lease = localTime(r,5,locking.isEmpty());
            var offsets = clock.getZone().getRules().getValidOffsets(lease);
            if (offsets.size() != 1) throw new Denied(); // Avoid accepting an ambiguous legacy local timestamp.
            return lease.toInstant(offsets.get(0)).toEpochMilli();
        }
    }

    private static LocalDateTime localTime(ResultSet result, int column, boolean sqlite) throws SQLException {
        try {
            if (!sqlite) return Objects.requireNonNull(result.getObject(column,LocalDateTime.class));
            // Same text format as MyBatis/JDBC 4.2 setObject(LocalDateTime) in the native task mapper.
            return LocalDateTime.parse(Objects.requireNonNull(result.getString(column)).replace(' ','T'));
        } catch (RuntimeException invalid) { throw new Denied(); }
    }

    private record NativeTask(String type, String state, String ownerType, String owner, String site, long schedule) {}
    private record Pin(long owner, PublishedProfile profile) {}

    private NativeTask nativeTask(Connection conn, String task, String lock) throws SQLException {
        try (var p = query(conn, """
            SELECT task_type,state,owner_type,owner_id,organization_id,schedule_version FROM tb_biz_task WHERE task_id=?
            """ + lock, task); var r = p.executeQuery()) {
            return r.next() ? new NativeTask(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6)) : null;
        }
    }

    private Pin pin(Connection conn, String task) throws SQLException {
        try (var p = query(conn, """
            SELECT owner_id,plugin_id,plugin_version,bundle_sha256,profile_id,detector
            FROM tb_vision_plugin_task_binding WHERE site_key=? AND task_id=?
            """, site,task); var r = p.executeQuery()) {
            return r.next() ? new Pin(r.getLong(1), new PublishedProfile(r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),"CPU")) : null;
        }
    }

    private boolean matches(NativeTask t, long owner) {
        return TASK_TYPE.equals(t.type) && "USER".equals(t.ownerType) && Long.toString(owner).equals(t.owner) && site.equals(t.site);
    }

    private static String lock(Connection conn) throws SQLException {
        return switch (conn.getMetaData().getDatabaseProductName()) {
            case "SQLite" -> ""; // Core's sequence UPDATE already acquired the database write lock.
            case "MySQL", "MariaDB", "PostgreSQL" -> " FOR UPDATE";
            default -> throw new SQLException("Unsupported native vision task database");
        };
    }

    private static boolean sameToken(String expected, String presented) {
        return expected != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean match(Pattern pattern, String value, int length) {
        return value != null && value.length() <= length && pattern.matcher(value).matches();
    }
}
