package io.github.lunasaw.voglander.repository.event;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SqlTypeValue;
import org.springframework.jdbc.core.StatementCreatorUtils;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConfig;

import com.baomidou.mybatisplus.annotation.DbType;

import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ChannelScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ResourceTarget;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.repository.config.DatabaseTypeDetector;
import io.github.lunasaw.voglander.repository.config.SqliteForeignKeys;

/**
 * Tri-dialect JDBC store for Device Perception Events V1.0 ({@code tb_event_source_state},
 * {@code tb_event}, {@code tb_event_signal}, 68 columns total).
 * <p>
 * Internal row records stay strictly within repository/manager boundaries and are never leaked to
 * service/web layers. On SQLite, every write transaction acquires {@code BEGIN IMMEDIATE} after
 * enabling and reading back {@code PRAGMA foreign_keys = 1} outside any transaction; on MySQL 8.4
 * and PostgreSQL 17, write lookups use {@code FOR UPDATE} row locks.
 */
@Repository
public class DeviceEventStore {

    private static final Logger log = LoggerFactory.getLogger(DeviceEventStore.class);
    private static final int IN_BATCH_SIZE = 200;

    /** All 22 columns of {@code tb_event_source_state} ({@code channelRef} is STORED generated, read-only). */
    public record EventSourceStateRow(
        String sourceId,
        String siteId,
        String protocol,
        String eventType,
        String deviceId,
        String channelId,
        String channelRef,
        String registrationId,
        String channelRegistrationId,
        String sourceFingerprint,
        String sourceIdentity,
        String dedupStrategy,
        String continuity,
        Integer baselineActive,
        long captureEpoch,
        String lastSequence,
        String sequenceScope,
        String lastOrderAt,
        String gapReason,
        String gapAt,
        long stateVersion,
        String updatedAt
    ) {}

    /** All 28 columns of {@code tb_event} ({@code channelRef}, {@code activeSlot}, {@code searchAt} are STORED generated, read-only). */
    public record EventRow(
        String eventId,
        String sourceId,
        String siteId,
        String protocol,
        String eventType,
        String deviceId,
        String channelId,
        String channelRef,
        String deviceName,
        String channelName,
        String sourceKey,
        String originalType,
        String eventMode,
        String status,
        long revision,
        Integer activeSlot,
        String occurredAt,
        String receivedAt,
        String updatedAt,
        String lastObservedAt,
        String endedAt,
        String searchAt,
        String description,
        String sourceLevel,
        String correlationKey,
        String lastSequence,
        String sequenceScope,
        String lastOrderAt
    ) {}

    /** All 18 columns of {@code tb_event_signal}. */
    public record EventSignalRow(
        String signalId,
        String sourceId,
        String dedupKey,
        String receivedAt,
        String outcome,
        String eventId,
        Long eventRevision,
        String detailClearedAt,
        String signalType,
        Integer active,
        String originalType,
        String occurredAt,
        String subscriptionEpoch,
        String sourceNotificationId,
        String sourceEventId,
        String sourceSequence,
        String sequenceScope,
        String attributesText
    ) {}

    public record EventPageQuery(
        String siteId,
        AuthorizedScope authorizedScope,
        String deviceId,
        String channelId,
        String protocol,
        String eventType,
        String eventMode,
        String status,
        String fromUtc30,
        String toUtc30,
        int page,
        int size
    ) {}

    /** Last confirmed removal in one sequence scope. A null scope denotes a time-only control. */
    public record DeletionOrderRow(String sequenceScope, String lastSequence, String lastOrderAt, long sourceVersion) {
        @Override
        public String toString() {
            return "DeletionOrderRow[redacted]";
        }
    }

    /** A cross-scope time may rule out stale data. It is never the time of an untimed sequence. */
    public record DeletionBounds(List<DeletionOrderRow> orders, String otherScopeClock) {
        public DeletionBounds {
            orders = List.copyOf(orders);
        }

        @Override
        public String toString() {
            return "DeletionBounds[redacted]";
        }
    }

    public record EventPageSlice(List<EventRow> items, long total) {}

    private record AuthorizedEventProjection(EventRow event, ResourceTarget target) {}

    private static final String SELECT_SOURCE = """
        SELECT source_id, site_id, protocol, event_type, device_id, channel_id, channel_ref,
               registration_id, channel_registration_id, source_fingerprint, source_identity,
               dedup_strategy, continuity, baseline_active, capture_epoch,
               last_sequence, sequence_scope, last_order_at, gap_reason, gap_at,
               state_version, updated_at
        FROM tb_event_source_state
        """;

    private static final String EVENT_COLUMNS_ALIASED = """
        e.event_id, e.source_id, e.site_id, e.protocol, e.event_type, e.device_id, e.channel_id, e.channel_ref,
        e.device_name, e.channel_name, e.source_key, e.original_type, e.event_mode, e.status, e.revision, e.active_slot,
        e.occurred_at, e.received_at, e.updated_at, e.last_observed_at, e.ended_at, e.search_at,
        e.description, e.source_level, e.correlation_key, e.last_sequence, e.sequence_scope, e.last_order_at
        """;

    private static final String SELECT_EVENT = "SELECT " + EVENT_COLUMNS_ALIASED + " FROM tb_event e ";

    private static final String SELECT_SIGNAL = """
        SELECT signal_id, source_id, dedup_key, received_at, outcome, event_id, event_revision,
               detail_cleared_at, signal_type, active, original_type, occurred_at, subscription_epoch,
               source_notification_id, source_event_id, source_sequence, sequence_scope, attributes_text
        FROM tb_event_signal
        """;

    private static final RowMapper<EventSourceStateRow> SOURCE_MAPPER = (rs, i) -> new EventSourceStateRow(
        rs.getString(1),
        rs.getString(2),
        rs.getString(3),
        rs.getString(4),
        rs.getString(5),
        rs.getString(6),
        rs.getString(7),
        rs.getString(8),
        rs.getString(9),
        rs.getString(10),
        rs.getString(11),
        rs.getString(12),
        rs.getString(13),
        getNullableInteger(rs, 14),
        rs.getLong(15),
        rs.getString(16),
        rs.getString(17),
        rs.getString(18),
        rs.getString(19),
        rs.getString(20),
        rs.getLong(21),
        rs.getString(22)
    );

    private static final RowMapper<EventRow> EVENT_MAPPER = (rs, i) -> mapEventRow(rs, 0);

    private static final RowMapper<AuthorizedEventProjection> AUTHORIZED_EVENT_MAPPER = (rs, i) -> new AuthorizedEventProjection(
        mapEventRow(rs, 0),
        new ResourceTarget(rs.getString(29), rs.getString(30), rs.getString(31))
    );

    private static final RowMapper<EventSignalRow> SIGNAL_MAPPER = (rs, i) -> new EventSignalRow(
        rs.getString(1),
        rs.getString(2),
        rs.getString(3),
        rs.getString(4),
        rs.getString(5),
        rs.getString(6),
        getNullableLong(rs, 7),
        rs.getString(8),
        rs.getString(9),
        getNullableInteger(rs, 10),
        rs.getString(11),
        rs.getString(12),
        rs.getString(13),
        rs.getString(14),
        rs.getString(15),
        rs.getString(16),
        rs.getString(17),
        rs.getString(18)
    );

    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final DbType dbType;
    private final TransactionTemplate requiredWriteTx;
    private final TransactionTemplate requiresNewWriteTx;

    public DeviceEventStore(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public DeviceEventStore(JdbcTemplate jdbc,
                            @Autowired(required = false) PlatformTransactionManager transactionManager) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
        this.dataSource = Objects.requireNonNull(jdbc.getDataSource(), "JdbcTemplate DataSource must not be null");
        this.dbType = DatabaseTypeDetector.detectDbType(this.dataSource);
        PlatformTransactionManager writeManager = this.dbType == DbType.SQLITE
            ? new SqliteImmediateWriteTransactionManager(this.dataSource)
            : (transactionManager != null ? transactionManager : new DataSourceTransactionManager(this.dataSource));
        this.requiredWriteTx = new TransactionTemplate(writeManager);
        this.requiredWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.requiresNewWriteTx = new TransactionTemplate(writeManager);
        this.requiresNewWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public DbType dialect() {
        return dbType;
    }

    /**
     * Executes work inside a write transaction ({@code PROPAGATION_REQUIRED}).
     * On SQLite, enables and reads back {@code PRAGMA foreign_keys = 1} outside any transaction
     * and acquires a {@code BEGIN IMMEDIATE} write transaction on the shared {@link DataSource}.
     */
    public <T> T executeInWriteTransaction(Supplier<T> work) {
        Objects.requireNonNull(work, "work must not be null");
        return requiredWriteTx.execute(status -> {
            verifySqliteForeignKeysIfTransactional();
            return work.get();
        });
    }

    /**
     * Executes work inside an independent write transaction ({@code PROPAGATION_REQUIRES_NEW}).
     * Used for per-batch signal-detail retention transactions and fresh-transaction conflict re-reads.
     */
    public <T> T executeInNewWriteTransaction(Supplier<T> work) {
        Objects.requireNonNull(work, "work must not be null");
        return requiresNewWriteTx.execute(status -> {
            verifySqliteForeignKeysIfTransactional();
            return work.get();
        });
    }

    // -------------------------------------------------------------------------
    // Source operations (tb_event_source_state)
    // -------------------------------------------------------------------------

    public Optional<EventSourceStateRow> findSourceByFingerprint(String siteId, String sourceFingerprint) {
        return jdbc.query(SELECT_SOURCE + " WHERE site_id = ? AND source_fingerprint = ?",
            SOURCE_MAPPER, siteId, sourceFingerprint).stream().findFirst();
    }

    public Optional<EventSourceStateRow> findSourceByFingerprintForUpdate(String siteId, String sourceFingerprint) {
        return jdbc.query(
            SELECT_SOURCE + " WHERE site_id = ? AND source_fingerprint = ?" + forUpdateClause(),
            SOURCE_MAPPER, siteId, sourceFingerprint
        ).stream().findFirst();
    }

    public Optional<EventSourceStateRow> findSourceByIdForUpdate(String sourceId) {
        return jdbc.query(
            SELECT_SOURCE + " WHERE source_id = ?" + forUpdateClause(),
            SOURCE_MAPPER, sourceId
        ).stream().findFirst();
    }

    public Optional<EventSourceStateRow> findSourceById(String sourceId) {
        return jdbc.query(
            SELECT_SOURCE + " WHERE source_id = ?",
            SOURCE_MAPPER, sourceId
        ).stream().findFirst();
    }

    private static final String SELECT_DELETION = """
        SELECT sequence_scope, last_sequence, last_order_at, source_version
        FROM tb_event_subscription_deletion WHERE source_id = ?
        """;
    private static final RowMapper<DeletionOrderRow> DELETION_MAPPER = (rs, index) ->
        new DeletionOrderRow(rs.getString(2) == null ? null : rs.getString(1),
            rs.getString(2), rs.getString(3), rs.getLong(4));

    /** One canonical unsigned counter per source and verified sequence scope, independent of event status. */
    public String findSourceSequenceForUpdate(String sourceId, String scope) {
        return jdbc.queryForList("SELECT last_sequence FROM tb_event_subscription_sequence "
            + "WHERE source_id = ? AND sequence_scope = ?" + forUpdateClause(),
            String.class, sourceId, scope).stream().findFirst().orElse(null);
    }

    /** Compare and swap under the owning source lock. The domain compares canonical decimal strings. */
    public int writeSourceSequence(String sourceId, String scope, String next, String previous) {
        if (previous == null) {
            return executeWriteUpdate("""
                INSERT INTO tb_event_subscription_sequence (source_id, sequence_scope, last_sequence)
                VALUES (?, ?, ?)
                """, sourceId, scope, next);
        }
        return executeWriteUpdate("""
            UPDATE tb_event_subscription_sequence SET last_sequence = ?
            WHERE source_id = ? AND sequence_scope = ? AND last_sequence = ?
            """, next, sourceId, scope, previous);
    }

    /** Under the source lock, keep sequence comparisons and independent time exclusions separate. */
    public DeletionBounds findDeletionBoundsForUpdate(String sourceId, String scope) {
        var orders = findDeletionOrdersForUpdate(sourceId, scope);
        if (orders.isEmpty()) {
            return new DeletionBounds(orders, null);
        }
        // The same scope is ordered by its reliable sequence even when the device clock goes back.
        String query = "SELECT confirmed_at FROM tb_event_subscription_clock WHERE source_id = ?"
            + (scope == null ? "" : " AND sequence_scope <> ?")
            + " ORDER BY confirmed_at DESC LIMIT 1" + forUpdateClause();
        Object[] args = scope == null ? new Object[] {sourceId} : new Object[] {sourceId, scope};
        var clock = jdbc.queryForList(query, String.class, args).stream().findFirst().orElse(null);
        return new DeletionBounds(orders, clock);
    }

    private List<DeletionOrderRow> findDeletionOrdersForUpdate(String sourceId, String scope) {
        var latest = jdbc.query(SELECT_DELETION + " ORDER BY source_version DESC LIMIT 1" + forUpdateClause(),
            DELETION_MAPPER, sourceId);
        if (latest.isEmpty() || Objects.equals(scope, latest.get(0).sequenceScope())) {
            return latest;
        }
        var matching = jdbc.query(SELECT_DELETION + " AND sequence_scope = ?" + forUpdateClause(),
            DELETION_MAPPER, sourceId, Objects.toString(scope, ""));
        return matching.isEmpty() ? latest : List.of(latest.get(0), matching.get(0));
    }

    /** One retained bound per property and scope. No credential, observation body or user data is copied. */
    public int writeDeletionOrder(String sourceId, DeletionOrderRow next, Long previousVersion) {
        String scope = Objects.toString(next.sequenceScope(), "");
        int writes = replaceDeletionOrder(sourceId, scope, next, previousVersion);
        if (writes != 1 || next.lastOrderAt() == null) {
            return writes;
        }
        // A later untimed or clock-regressed sequence cannot erase an earlier confirmed exclusion.
        var clock = jdbc.queryForList("SELECT confirmed_at FROM tb_event_subscription_clock "
            + "WHERE source_id = ? AND sequence_scope = ?" + forUpdateClause(), String.class, sourceId, scope);
        if (clock.isEmpty()) {
            return executeWriteUpdate("""
                INSERT INTO tb_event_subscription_clock (source_id, sequence_scope, confirmed_at, source_version)
                VALUES (?, ?, ?, ?)
                """, sourceId, scope, next.lastOrderAt(), next.sourceVersion());
        }
        if (clock.get(0).compareTo(next.lastOrderAt()) >= 0) {
            return writes;
        }
        return executeWriteUpdate("""
            UPDATE tb_event_subscription_clock SET confirmed_at = ?, source_version = ?
            WHERE source_id = ? AND sequence_scope = ? AND confirmed_at = ? AND source_version < ?
            """, next.lastOrderAt(), next.sourceVersion(), sourceId, scope, clock.get(0), next.sourceVersion());
    }

    private int replaceDeletionOrder(String sourceId, String scope, DeletionOrderRow next, Long previousVersion) {
        if (previousVersion == null) {
            return executeWriteUpdate("""
                INSERT INTO tb_event_subscription_deletion
                    (source_id, sequence_scope, last_sequence, last_order_at, source_version)
                VALUES (?, ?, ?, ?, ?)
                """, sourceId, scope, next.lastSequence(), next.lastOrderAt(), next.sourceVersion());
        }
        return executeWriteUpdate("""
            UPDATE tb_event_subscription_deletion SET last_sequence = ?, last_order_at = ?, source_version = ?
            WHERE source_id = ? AND sequence_scope = ? AND source_version = ? AND source_version < ?
            """, next.lastSequence(), next.lastOrderAt(), next.sourceVersion(), sourceId, scope,
            previousVersion, next.sourceVersion());
    }

    public int insertSource(EventSourceStateRow row) {
        Objects.requireNonNull(row, "row must not be null");
        return executeWriteUpdate("""
            INSERT INTO tb_event_source_state (
                source_id, site_id, protocol, event_type, device_id, channel_id,
                registration_id, channel_registration_id, source_fingerprint, source_identity,
                dedup_strategy, continuity, baseline_active, capture_epoch,
                last_sequence, sequence_scope, last_order_at, gap_reason, gap_at,
                state_version, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            row.sourceId(), row.siteId(), row.protocol(), row.eventType(), row.deviceId(), row.channelId(),
            row.registrationId(), row.channelRegistrationId(), row.sourceFingerprint(), row.sourceIdentity(),
            row.dedupStrategy(), row.continuity(), row.baselineActive(), row.captureEpoch(),
            row.lastSequence(), row.sequenceScope(), row.lastOrderAt(), row.gapReason(), row.gapAt(),
            row.stateVersion(), row.updatedAt());
    }

    public int updateSourceConditional(String sourceId, long expectedStateVersion, long expectedCaptureEpoch,
                                       String expectedContinuity, EventSourceStateRow updated) {
        Objects.requireNonNull(updated, "updated must not be null");
        return executeWriteUpdate("""
            UPDATE tb_event_source_state
            SET continuity = ?,
                baseline_active = ?,
                capture_epoch = ?,
                last_sequence = ?,
                sequence_scope = ?,
                last_order_at = ?,
                gap_reason = ?,
                gap_at = ?,
                state_version = ?,
                updated_at = ?
            WHERE source_id = ?
              AND state_version = ?
              AND capture_epoch = ?
              AND continuity = ?
            """,
            updated.continuity(), updated.baselineActive(), updated.captureEpoch(),
            updated.lastSequence(), updated.sequenceScope(), updated.lastOrderAt(),
            updated.gapReason(), updated.gapAt(), updated.stateVersion(), updated.updatedAt(),
            sourceId, expectedStateVersion, expectedCaptureEpoch, expectedContinuity);
    }

    // -------------------------------------------------------------------------
    // Event operations (tb_event)
    // -------------------------------------------------------------------------

    public Optional<EventRow> findEventById(String eventId) {
        return jdbc.query(
            SELECT_EVENT + " WHERE e.event_id = ?",
            EVENT_MAPPER, eventId
        ).stream().findFirst();
    }

    public Optional<EventRow> findEventByIdForUpdate(String eventId) {
        return jdbc.query(
            SELECT_EVENT + " WHERE e.event_id = ?" + forUpdateClause(),
            EVENT_MAPPER, eventId
        ).stream().findFirst();
    }

    public Optional<EventRow> findActiveEventBySourceForUpdate(String sourceId) {
        return jdbc.query(
            SELECT_EVENT + " WHERE e.source_id = ? AND e.active_slot = 1" + forUpdateClause(),
            EVENT_MAPPER, sourceId
        ).stream().findFirst();
    }

    public boolean hasUnknownEventForUpdate(String sourceId) {
        return !jdbc.query("SELECT e.event_id FROM tb_event e WHERE e.source_id = ? AND e.status = 'UNKNOWN' LIMIT 1"
            + forUpdateClause(), (rs, rowNum) -> rs.getString(1), sourceId).isEmpty();
    }

    public List<EventRow> findEventsByCorrelationKeyForUpdate(String sourceId, String correlationKey) {
        return jdbc.query(
            SELECT_EVENT + " WHERE e.source_id = ? AND e.correlation_key = ? ORDER BY e.updated_at DESC, e.event_id DESC"
                + forUpdateClause(),
            EVENT_MAPPER, sourceId, correlationKey
        );
    }

    public int insertEvent(EventRow row) {
        Objects.requireNonNull(row, "row must not be null");
        return executeWriteUpdate("""
            INSERT INTO tb_event (
                event_id, source_id, site_id, protocol, event_type, device_id, channel_id,
                device_name, channel_name, source_key, original_type, event_mode, status, revision,
                occurred_at, received_at, updated_at, last_observed_at, ended_at,
                description, source_level, correlation_key, last_sequence, sequence_scope, last_order_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            row.eventId(), row.sourceId(), row.siteId(), row.protocol(), row.eventType(),
            row.deviceId(), row.channelId(), row.deviceName(), row.channelName(),
            row.sourceKey(), row.originalType(), row.eventMode(), row.status(), row.revision(),
            row.occurredAt(), row.receivedAt(), row.updatedAt(), row.lastObservedAt(), row.endedAt(),
            row.description(), row.sourceLevel(), row.correlationKey(),
            row.lastSequence(), row.sequenceScope(), row.lastOrderAt());
    }

    public int updateEventConditional(String sourceId, String eventId, String expectedStatus,
                                      long expectedRevision, EventRow updated) {
        Objects.requireNonNull(updated, "updated must not be null");
        return executeWriteUpdate("""
            UPDATE tb_event
            SET status = ?,
                revision = ?,
                occurred_at = ?,
                updated_at = ?,
                last_observed_at = ?,
                ended_at = ?,
                correlation_key = ?,
                last_sequence = ?,
                sequence_scope = ?,
                last_order_at = ?
            WHERE source_id = ?
              AND event_id = ?
              AND status = ?
              AND revision = ?
            """,
            updated.status(), updated.revision(), updated.occurredAt(), updated.updatedAt(),
            updated.lastObservedAt(), updated.endedAt(), updated.correlationKey(),
            updated.lastSequence(), updated.sequenceScope(), updated.lastOrderAt(),
            sourceId, eventId, expectedStatus, expectedRevision);
    }

    // -------------------------------------------------------------------------
    // Signal operations (tb_event_signal)
    // -------------------------------------------------------------------------

    public Optional<EventSignalRow> findSignalByDedupKey(String sourceId, String dedupKey) {
        return jdbc.query(
            SELECT_SIGNAL + " WHERE source_id = ? AND dedup_key = ?",
            SIGNAL_MAPPER, sourceId, dedupKey
        ).stream().findFirst();
    }

    public Optional<EventSignalRow> findSignalById(String signalId) {
        return jdbc.query(
            SELECT_SIGNAL + " WHERE signal_id = ?",
            SIGNAL_MAPPER, signalId
        ).stream().findFirst();
    }

    public int insertSignal(EventSignalRow row) {
        Objects.requireNonNull(row, "row must not be null");
        return executeWriteUpdate("""
            INSERT INTO tb_event_signal (
                signal_id, source_id, dedup_key, received_at, outcome, event_id, event_revision,
                detail_cleared_at, signal_type, active, original_type, occurred_at, subscription_epoch,
                source_notification_id, source_event_id, source_sequence, sequence_scope, attributes_text
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            row.signalId(), row.sourceId(), row.dedupKey(), row.receivedAt(), row.outcome(),
            row.eventId(), row.eventRevision(), row.detailClearedAt(), row.signalType(),
            row.active(), row.originalType(), row.occurredAt(), row.subscriptionEpoch(),
            row.sourceNotificationId(), row.sourceEventId(), row.sourceSequence(),
            row.sequenceScope(), row.attributesText());
    }

    // -------------------------------------------------------------------------
    // Authorized read / page queries (joined with immutable source identity)
    // -------------------------------------------------------------------------

    public Optional<EventRow> findAuthorizedEventById(String eventId, AuthorizedScope scope) {
        if (eventId == null || eventId.isBlank() || scope == null
                || scope.mode() == ScopeMode.DENIED || scope.siteId() == null) {
            return Optional.empty();
        }
        String sql = "SELECT " + EVENT_COLUMNS_ALIASED
            + ", s.site_id, s.registration_id, s.channel_registration_id "
            + "FROM tb_event e INNER JOIN tb_event_source_state s ON s.source_id = e.source_id "
            + "WHERE e.event_id = ? AND e.site_id = ? AND s.site_id = ?";
        return jdbc.query(sql, AUTHORIZED_EVENT_MAPPER, eventId, scope.siteId(), scope.siteId())
            .stream()
            .findFirst()
            .filter(projected -> scope.permits(projected.target()))
            .map(AuthorizedEventProjection::event);
    }

    public EventPageSlice queryAuthorizedPage(EventPageQuery query) {
        Objects.requireNonNull(query, "query must not be null");
        if (query.page() < 1 || query.size() < 1) {
            throw new IllegalArgumentException("page and size must be >= 1");
        }
        AuthorizedScope scope = query.authorizedScope();
        if (scope == null || scope.mode() == ScopeMode.DENIED
                || scope.siteId() == null || query.siteId() == null
                || !scope.siteId().equals(query.siteId())) {
            return new EventPageSlice(List.of(), 0L);
        }
        if (scope.mode() == ScopeMode.SCOPED
                && scope.allowedRegistrations().isEmpty()
                && scope.allowedChannels().isEmpty()) {
            return new EventPageSlice(List.of(), 0L);
        }

        StringBuilder fromWhere = new StringBuilder(
            "FROM tb_event e INNER JOIN tb_event_source_state s ON s.source_id = e.source_id "
                + "WHERE e.site_id = ? AND s.site_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(query.siteId());
        args.add(query.siteId());

        appendScopeFilter(fromWhere, args, scope);
        appendOptionalFilters(fromWhere, args, query);

        // One statement gives the count and keys the same read view, including on an empty last page.
        // Materialize only the keys before LIMIT. Read the 28 event columns for the requested page only.
        String sql = "WITH matching_events AS (SELECT e.event_id, e.search_at " + fromWhere + "), "
            + "page_keys AS (SELECT event_id, search_at FROM matching_events "
            + "ORDER BY search_at DESC, event_id DESC LIMIT ? OFFSET ?) "
            + "SELECT " + EVENT_COLUMNS_ALIASED + ", totals.matched_count "
            + "FROM (SELECT COUNT(*) AS matched_count FROM matching_events) totals "
            + "LEFT JOIN page_keys k ON 1 = 1 LEFT JOIN tb_event e ON e.event_id = k.event_id "
            + "ORDER BY k.search_at DESC, k.event_id DESC";
        args.add(query.size());
        args.add((long) (query.page() - 1) * query.size());
        return jdbc.query(sql, rs -> {
            List<EventRow> items = new ArrayList<>();
            long total = 0L;
            while (rs.next()) {
                total = rs.getLong("matched_count");
                if (rs.getString(1) != null) {
                    items.add(mapEventRow(rs, 0));
                }
            }
            return new EventPageSlice(items, total);
        }, args.toArray());
    }

    // -------------------------------------------------------------------------
    // Retention operations (tb_event_signal detail clearing only; never deletes rows)
    // -------------------------------------------------------------------------

    public List<String> findRetentionCandidateIds(String cutoffUtc30, int limit) {
        if (cutoffUtc30 == null || cutoffUtc30.length() != 30) {
            throw new IllegalArgumentException("cutoffUtc30 must be a 30-char fixed-width UTC timestamp");
        }
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1");
        }
        return jdbc.queryForList("""
            SELECT signal_id
            FROM tb_event_signal
            WHERE detail_cleared_at IS NULL AND received_at < ?
            ORDER BY received_at ASC, signal_id ASC
            LIMIT ?
            """, String.class, cutoffUtc30, limit);
    }

    /**
     * Atomically clears all 10 signal-detail columns and sets {@code detail_cleared_at = nowUtc30}
     * iff the signal has not yet been cleared, {@code received_at < cutoffUtc30}, and
     * {@code nowUtc30 >= received_at} (protecting {@code ck_sg_detail} against clock rollback).
     */
    public int clearSignalDetailsConditional(String signalId, String cutoffUtc30, String nowUtc30) {
        return executeWriteUpdate("""
            UPDATE tb_event_signal
            SET detail_cleared_at = ?,
                signal_type = NULL,
                active = NULL,
                original_type = NULL,
                occurred_at = NULL,
                subscription_epoch = NULL,
                source_notification_id = NULL,
                source_event_id = NULL,
                source_sequence = NULL,
                sequence_scope = NULL,
                attributes_text = NULL
            WHERE signal_id = ?
              AND detail_cleared_at IS NULL
              AND received_at < ?
              AND ? >= received_at
            """,
            nowUtc30, signalId, cutoffUtc30, nowUtc30);
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private String forUpdateClause() {
        return dbType == DbType.SQLITE ? "" : " FOR UPDATE";
    }

    private void verifySqliteForeignKeysIfTransactional() {
        if (dbType != DbType.SQLITE) {
            return;
        }
        Connection con = DataSourceUtils.getConnection(dataSource);
        try {
            SqliteForeignKeys.verifyEnabled(con);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify SQLite PRAGMA foreign_keys", e);
        } finally {
            DataSourceUtils.releaseConnection(con, dataSource);
        }
    }

    private int executeWriteUpdate(String sql, Object... args) {
        if (dbType != DbType.SQLITE) {
            return jdbc.update(sql, args);
        }
        Integer updated = jdbc.execute((ConnectionCallback<Integer>) con -> {
            SqliteForeignKeys.enableAndVerify(con);
            try (PreparedStatement ps = con.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    StatementCreatorUtils.setParameterValue(ps, i + 1, SqlTypeValue.TYPE_UNKNOWN, args[i]);
                }
                return ps.executeUpdate();
            }
        });
        return updated == null ? 0 : updated;
    }

    private static void appendScopeFilter(StringBuilder where, List<Object> args, AuthorizedScope scope) {
        if (!scope.deniedRegistrations().isEmpty()) {
            List<String> deniedRegs = sortedStrings(scope.deniedRegistrations());
            for (int start = 0; start < deniedRegs.size(); start += IN_BATCH_SIZE) {
                List<String> chunk = deniedRegs.subList(start, Math.min(start + IN_BATCH_SIZE, deniedRegs.size()));
                where.append(" AND s.registration_id NOT IN (").append(placeholders(chunk.size())).append(")");
                args.addAll(chunk);
            }
        }
        if (!scope.deniedChannels().isEmpty()) {
            List<ChannelScope> deniedChs = sortedChannels(scope.deniedChannels());
            // Guard SQL 3-valued NULL semantics: channel-level denies never deny device-level events
            // whose s.channel_registration_id IS NULL. Chunk row-value IN by IN_BATCH_SIZE to avoid
            // deep OR trees (SQLITE_MAX_EXPR_DEPTH) across SQLite 3.15+, MySQL 8.4, and PostgreSQL 17.
            for (int start = 0; start < deniedChs.size(); start += IN_BATCH_SIZE) {
                List<ChannelScope> chunk = deniedChs.subList(start, Math.min(start + IN_BATCH_SIZE, deniedChs.size()));
                where.append(" AND (s.channel_registration_id IS NULL OR (s.registration_id, s.channel_registration_id) NOT IN (")
                    .append(pairPlaceholders(chunk.size()))
                    .append("))");
                for (ChannelScope cs : chunk) {
                    args.add(cs.registrationId());
                    args.add(cs.channelRegistrationId());
                }
            }
        }
        if (scope.mode() == ScopeMode.SCOPED) {
            List<String> allowedRegs = sortedStrings(scope.allowedRegistrations());
            List<ChannelScope> allowedChs = sortedChannels(scope.allowedChannels());
            where.append(" AND (");
            boolean needOr = false;
            for (int start = 0; start < allowedRegs.size(); start += IN_BATCH_SIZE) {
                List<String> chunk = allowedRegs.subList(start, Math.min(start + IN_BATCH_SIZE, allowedRegs.size()));
                if (needOr) {
                    where.append(" OR ");
                }
                where.append("s.registration_id IN (").append(placeholders(chunk.size())).append(")");
                args.addAll(chunk);
                needOr = true;
            }
            for (int start = 0; start < allowedChs.size(); start += IN_BATCH_SIZE) {
                List<ChannelScope> chunk = allowedChs.subList(start, Math.min(start + IN_BATCH_SIZE, allowedChs.size()));
                if (needOr) {
                    where.append(" OR ");
                }
                where.append("(s.registration_id, s.channel_registration_id) IN (")
                    .append(pairPlaceholders(chunk.size()))
                    .append(")");
                for (ChannelScope cs : chunk) {
                    args.add(cs.registrationId());
                    args.add(cs.channelRegistrationId());
                }
                needOr = true;
            }
            where.append(")");
        }
    }

    private static void appendOptionalFilters(StringBuilder where, List<Object> args, EventPageQuery query) {
        if (query.deviceId() != null) {
            where.append(" AND e.device_id = ?");
            args.add(query.deviceId());
        }
        if (query.channelId() != null) {
            where.append(" AND e.channel_id = ?");
            args.add(query.channelId());
        }
        if (query.protocol() != null) {
            where.append(" AND e.protocol = ?");
            args.add(query.protocol());
        }
        if (query.eventType() != null) {
            where.append(" AND e.event_type = ?");
            args.add(query.eventType());
        }
        if (query.eventMode() != null) {
            where.append(" AND e.event_mode = ?");
            args.add(query.eventMode());
        }
        if (query.status() != null) {
            where.append(" AND e.status = ?");
            args.add(query.status());
        }
        if (query.fromUtc30() != null) {
            where.append(" AND e.search_at >= ?");
            args.add(query.fromUtc30());
        }
        if (query.toUtc30() != null) {
            where.append(" AND e.search_at < ?");
            args.add(query.toUtc30());
        }
    }

    private static EventRow mapEventRow(ResultSet rs, int offset) throws SQLException {
        return new EventRow(
            rs.getString(offset + 1),
            rs.getString(offset + 2),
            rs.getString(offset + 3),
            rs.getString(offset + 4),
            rs.getString(offset + 5),
            rs.getString(offset + 6),
            rs.getString(offset + 7),
            rs.getString(offset + 8),
            rs.getString(offset + 9),
            rs.getString(offset + 10),
            rs.getString(offset + 11),
            rs.getString(offset + 12),
            rs.getString(offset + 13),
            rs.getString(offset + 14),
            rs.getLong(offset + 15),
            getNullableInteger(rs, offset + 16),
            rs.getString(offset + 17),
            rs.getString(offset + 18),
            rs.getString(offset + 19),
            rs.getString(offset + 20),
            rs.getString(offset + 21),
            rs.getString(offset + 22),
            rs.getString(offset + 23),
            rs.getString(offset + 24),
            rs.getString(offset + 25),
            rs.getString(offset + 26),
            rs.getString(offset + 27),
            rs.getString(offset + 28)
        );
    }

    private static Integer getNullableInteger(ResultSet rs, int index) throws SQLException {
        int value = rs.getInt(index);
        return rs.wasNull() ? null : value;
    }

    private static Long getNullableLong(ResultSet rs, int index) throws SQLException {
        long value = rs.getLong(index);
        return rs.wasNull() ? null : value;
    }

    private static List<String> sortedStrings(Set<String> values) {
        List<String> list = new ArrayList<>(values);
        Collections.sort(list);
        return list;
    }

    private static List<ChannelScope> sortedChannels(Set<ChannelScope> values) {
        List<ChannelScope> list = new ArrayList<>(values);
        list.sort(Comparator.comparing(ChannelScope::registrationId)
            .thenComparing(ChannelScope::channelRegistrationId));
        return list;
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private static String pairPlaceholders(int count) {
        return String.join(", ", Collections.nCopies(count, "(?, ?)"));
    }

    /**
     * Spring {@link PlatformTransactionManager} for SQLite event writes that binds the exact
     * application {@link DataSource} key in {@link TransactionSynchronizationManager}, enables
     * and reads back {@code PRAGMA foreign_keys = 1} outside any transaction, and starts every
     * write transaction in {@code BEGIN IMMEDIATE} mode while supporting {@code afterCommit}
     * synchronizations and {@code PROPAGATION_REQUIRES_NEW} suspend/resume.
     */
    private static final class SqliteImmediateWriteTransactionManager extends AbstractPlatformTransactionManager {

        private final DataSource dataSource;

        SqliteImmediateWriteTransactionManager(DataSource dataSource) {
            this.dataSource = dataSource;
        }

        private static final class SqliteConnectionHolder extends ConnectionHolder {
            SqliteConnectionHolder(Connection connection) {
                super(connection);
            }

            void markTransactionActive() {
                setTransactionActive(true);
            }

            boolean isTxActive() {
                return isTransactionActive();
            }
        }

        private static final class SqliteTxObject {
            ConnectionHolder connectionHolder;
            boolean newConnectionHolder;
            boolean mustRestoreAutoCommit;
            SQLiteConfig.TransactionMode previousTransactionMode;
        }

        @Override
        protected Object doGetTransaction() throws TransactionException {
            SqliteTxObject tx = new SqliteTxObject();
            tx.connectionHolder = (ConnectionHolder) TransactionSynchronizationManager.getResource(dataSource);
            return tx;
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) throws TransactionException {
            SqliteTxObject tx = (SqliteTxObject) transaction;
            if (tx.connectionHolder == null) {
                return false;
            }
            if (tx.connectionHolder instanceof SqliteConnectionHolder sqliteHolder) {
                return sqliteHolder.isTxActive();
            }
            return tx.connectionHolder.isSynchronizedWithTransaction()
                && TransactionSynchronizationManager.isActualTransactionActive();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
            SqliteTxObject tx = (SqliteTxObject) transaction;
            Connection con = null;
            try {
                if (tx.connectionHolder == null || tx.connectionHolder.isSynchronizedWithTransaction()) {
                    con = dataSource.getConnection();
                    tx.connectionHolder = new SqliteConnectionHolder(con);
                    tx.newConnectionHolder = true;
                } else {
                    con = tx.connectionHolder.getConnection();
                }
                tx.connectionHolder.setSynchronizedWithTransaction(true);

                if (con.getAutoCommit()) {
                    // Enable PRAGMA foreign_keys = ON and verify readback == 1 BEFORE BEGIN IMMEDIATE.
                    SqliteForeignKeys.enableAndVerify(con);
                    tx.previousTransactionMode =
                        SqliteForeignKeys.setTransactionMode(con, SQLiteConfig.TransactionMode.IMMEDIATE);
                    tx.mustRestoreAutoCommit = true;
                    con.setAutoCommit(false);
                    // sqlite-jdbc starts the next transaction inside commit()/rollback() using
                    // connectionConfig.getTransactionMode(). Switch to DEFERRED immediately after
                    // BEGIN IMMEDIATE has begun so commit()/rollback() never re-acquires a write lock
                    // across afterCommit() callbacks; tx.previousTransactionMode is restored on cleanup.
                    SqliteForeignKeys.setTransactionMode(con, SQLiteConfig.TransactionMode.DEFERRED);
                }
                // Confirm PRAGMA foreign_keys == 1 inside the active transaction (fail-closed).
                SqliteForeignKeys.verifyEnabled(con);

                if (tx.connectionHolder instanceof SqliteConnectionHolder sqliteHolder) {
                    sqliteHolder.markTransactionActive();
                }
                if (tx.newConnectionHolder) {
                    TransactionSynchronizationManager.bindResource(dataSource, tx.connectionHolder);
                }
            } catch (Throwable ex) {
                if (tx.newConnectionHolder && con != null) {
                    restoreConnectionQuietly(con, tx);
                    DataSourceUtils.releaseConnection(con, dataSource);
                    tx.connectionHolder = null;
                }
                if (ex instanceof IllegalStateException ise) {
                    throw ise;
                }
                throw new CannotCreateTransactionException("Could not begin SQLite IMMEDIATE write transaction", ex);
            }
        }

        @Override
        protected Object doSuspend(Object transaction) throws TransactionException {
            SqliteTxObject tx = (SqliteTxObject) transaction;
            tx.connectionHolder = null;
            return TransactionSynchronizationManager.unbindResource(dataSource);
        }

        @Override
        protected void doResume(Object transaction, Object suspendedResources) throws TransactionException {
            TransactionSynchronizationManager.bindResource(dataSource, suspendedResources);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
            SqliteTxObject tx = (SqliteTxObject) status.getTransaction();
            try {
                tx.connectionHolder.getConnection().commit();
            } catch (SQLException ex) {
                throw new TransactionSystemException("Could not commit SQLite IMMEDIATE write transaction", ex);
            }
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
            SqliteTxObject tx = (SqliteTxObject) status.getTransaction();
            try {
                tx.connectionHolder.getConnection().rollback();
            } catch (SQLException ex) {
                throw new TransactionSystemException("Could not roll back SQLite IMMEDIATE write transaction", ex);
            }
        }

        @Override
        protected void doSetRollbackOnly(DefaultTransactionStatus status) throws TransactionException {
            SqliteTxObject tx = (SqliteTxObject) status.getTransaction();
            tx.connectionHolder.setRollbackOnly();
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            SqliteTxObject tx = (SqliteTxObject) transaction;
            if (tx.newConnectionHolder) {
                TransactionSynchronizationManager.unbindResourceIfPossible(dataSource);
            }
            if (tx.connectionHolder != null) {
                Connection con = tx.connectionHolder.getConnection();
                restoreConnectionQuietly(con, tx);
                if (tx.newConnectionHolder) {
                    DataSourceUtils.releaseConnection(con, dataSource);
                }
                tx.connectionHolder.clear();
            }
        }

        private static void restoreConnectionQuietly(Connection con, SqliteTxObject tx) {
            if (con == null) {
                return;
            }
            try {
                if (tx.mustRestoreAutoCommit && !con.isClosed() && !con.getAutoCommit()) {
                    con.setAutoCommit(true);
                }
            } catch (Throwable ex) {
                log.debug("Could not restore autoCommit on SQLite connection", ex);
            }
            try {
                if (tx.previousTransactionMode != null && !con.isClosed()) {
                    SqliteForeignKeys.setTransactionMode(con, tx.previousTransactionMode);
                }
            } catch (Throwable ex) {
                log.debug("Could not restore SQLite transaction mode", ex);
            }
        }
    }
}
