package io.github.lunasaw.voglander.repository.event;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionPermit.State;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite.StoredSource;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventGapReasonEnum;

/** Identity-scoped leases. Every ownership mutation occurs in a DeviceEventStore write transaction. */
@Repository
public class EventSubscriptionLeaseStore {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(9).toFormatter(Locale.ROOT);
    private static final String SELECT = """
        SELECT site_id, registration_id, device_id, holder_node_id, subscription_epoch, lease_version,
               auth_version, lease_until, lease_state, topic_mask, policy_digest, gap_reason
          FROM tb_event_subscription_lease
        """;
    private static final RowMapper<SubscriptionPermit> MAPPER = (rs, n) -> new SubscriptionPermit(
        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getLong(6),
        rs.getLong(7), Instant.parse(rs.getString(8)), State.valueOf(rs.getString(9)), rs.getInt(10), rs.getString(11),
        rs.getString(12) == null ? null : DeviceEventGapReasonEnum.valueOf(rs.getString(12)));

    private final JdbcTemplate jdbc;
    private final Supplier<Instant> timeSource;

    @Autowired
    public EventSubscriptionLeaseStore(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    public EventSubscriptionLeaseStore(JdbcTemplate jdbc, Supplier<Instant> timeSource) {
        this.jdbc = jdbc;
        this.timeSource = timeSource;
    }

    /**
     * Read after acquiring locks. PostgreSQL CURRENT_TIMESTAMP is the transaction start time and cannot
     * be used as a fence. Never derive remaining ownership from the node or the camera wall clock.
     */
    public Instant databaseNow() {
        if (timeSource != null) {
            return timeSource.get();
        }
        return jdbc.execute((ConnectionCallback<Instant>) connection -> {
            String sql = switch (connection.getMetaData().getDatabaseProductName()) {
                case "SQLite" -> "SELECT strftime('%Y-%m-%dT%H:%M:%f000000Z','now')";
                case "MySQL" -> "SELECT DATE_FORMAT(UTC_TIMESTAMP(6),'%Y-%m-%dT%H:%i:%s.%f000Z')";
                case "PostgreSQL" -> """
                    SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"000Z"')
                    """;
                default -> throw new IllegalStateException("Unsupported event database");
            };
            try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
                if (!result.next()) {
                    throw new IllegalStateException("Subscription clock unavailable");
                }
                return Instant.parse(result.getString(1));
            }
        });
    }

    public Optional<SubscriptionPermit> lock(String site, String registration) {
        return jdbc.query(SELECT + " WHERE site_id=? AND registration_id=?" + EventRegistrationIdentityStore.writeLock(jdbc),
            MAPPER, site, registration).stream().findFirst();
    }

    public boolean insert(SubscriptionPermit value, Instant updated) {
        return jdbc.update("""
            INSERT INTO tb_event_subscription_lease
                (site_id, registration_id, protocol, device_id, holder_node_id, subscription_epoch, lease_version,
                 auth_version, lease_until, lease_state, topic_mask, policy_digest, gap_reason, updated_at)
            VALUES (?,?,'ONVIF',?,?,?,?,?,?,?,?,?,?,?)
            """, value.siteId(), value.registrationId(), value.deviceId(), value.holderNodeId(), value.generation(),
            value.version(), value.authVersion(), UTC.format(value.expiresAt()), value.state().name(), value.topicMask(),
            value.policyDigest(), reason(value), UTC.format(updated)) == 1;
    }

    /** Called only after locking the exact previous owner. A stale token can never overwrite a new generation. */
    public boolean replace(SubscriptionPermit expected, SubscriptionPermit next, Instant now) {
        if (!expected.registrationId().equals(next.registrationId()) || !expected.siteId().equals(next.siteId())
                || !expected.deviceId().equals(next.deviceId()) || !expected.policyDigest().equals(next.policyDigest())
                || next.version() != Math.incrementExact(expected.version())) {
            return false;
        }
        boolean takeover = !expected.currentAt(now);
        boolean deletion = !takeover && expected.state() == State.ACTIVE && next.equals(expected.afterDeletion());
        if (takeover ? next.generation() != Math.incrementExact(expected.generation()) || next.state() != State.GAPPING
                : !next.holderNodeId().equals(expected.holderNodeId())
                    || next.generation() != expected.generation() && !deletion) {
            return false;
        }
        // Preserve the requested operation, but test its deadline against the clock at the write.
        String condition = takeover ? " AND (lease_state='RELEASED' OR lease_until<=?)" : " AND lease_until>?";
        return jdbc.update("""
            UPDATE tb_event_subscription_lease
               SET holder_node_id=?, subscription_epoch=?, lease_version=?, auth_version=?, lease_until=?,
                   lease_state=?, topic_mask=?, gap_reason=?, updated_at=?
             WHERE site_id=? AND registration_id=? AND device_id=? AND holder_node_id=? AND subscription_epoch=?
               AND lease_version=? AND auth_version=? AND lease_until=? AND lease_state=? AND policy_digest=?
            """ + condition, next.holderNodeId(), next.generation(), next.version(), next.authVersion(),
            UTC.format(next.expiresAt()), next.state().name(), next.topicMask(), reason(next), UTC.format(now),
            expected.siteId(), expected.registrationId(), expected.deviceId(), expected.holderNodeId(),
            expected.generation(), expected.version(), expected.authVersion(), UTC.format(expected.expiresAt()),
            expected.state().name(), expected.policyDigest(), UTC.format(databaseNow())) == 1;
    }

    private static String reason(SubscriptionPermit value) {
        return value.gapReason() == null ? null : value.gapReason().name();
    }

    public Optional<ActiveSubscription> activeForSource(String site, String sourceId) {
        return jdbc.query("""
            SELECT s.source_id, l.subscription_epoch, l.holder_node_id, l.lease_until
              FROM tb_event_source_state s
              JOIN tb_event_subscription_lease l
                ON l.site_id=s.site_id AND l.registration_id=s.registration_id
               AND l.device_id=s.device_id AND l.protocol=s.protocol
              JOIN tb_device_registration_identity d
                ON d.site_id=l.site_id AND d.registration_id=l.registration_id
               AND d.status='ACTIVE' AND d.auth_version=l.auth_version
              LEFT JOIN tb_channel_registration_identity c
                ON c.site_id=d.site_id AND c.registration_id=d.registration_id AND c.channel_id=s.channel_id
               AND c.channel_registration_id=s.channel_registration_id AND c.status='ACTIVE'
             WHERE s.site_id=? AND s.source_id=? AND l.lease_state='ACTIVE'
               AND (s.channel_registration_id IS NULL OR c.channel_registration_id IS NOT NULL)
            """, (rs, n) -> new ActiveSubscription(rs.getString(1), rs.getString(2), rs.getString(3),
                Instant.parse(rs.getString(4))), site, sourceId).stream().findFirst()
            .filter(value -> databaseNow().isBefore(value.leaseExpiresAt()));
    }

    public boolean matches(ResolvedEventSource source, StoredSource lookup) {
        return jdbc.query("""
            SELECT channel_id, channel_registration_id
              FROM tb_event_source_state
             WHERE site_id=? AND source_id=? AND source_fingerprint=? AND registration_id=?
               AND device_id=? AND protocol='ONVIF'
            """, (rs, n) -> java.util.Objects.equals(rs.getString(1), source.channelId())
                && java.util.Objects.equals(rs.getString(2), source.channelRegistrationId()), source.siteId(),
            lookup.sourceId(), lookup.fingerprint(), source.registrationId(), source.deviceId()).stream()
            .findFirst().orElse(false);
    }

    public Optional<String> outstanding(SubscriptionPermit value) {
        return jdbc.queryForList("""
            SELECT source_id FROM tb_event_source_state
             WHERE site_id=? AND registration_id=? AND protocol='ONVIF' AND continuity='LIVE'
             ORDER BY source_id LIMIT 1
            """, String.class, value.siteId(), value.registrationId()).stream().findFirst();
    }

    public List<SubscriptionPermit> expired(String site, int limit) {
        return jdbc.query(SELECT + """
             WHERE site_id=? AND lease_until<=? AND lease_state<>'RELEASED'
             ORDER BY lease_until, registration_id LIMIT ?
            """, MAPPER, site, UTC.format(databaseNow()), limit);
    }
}
