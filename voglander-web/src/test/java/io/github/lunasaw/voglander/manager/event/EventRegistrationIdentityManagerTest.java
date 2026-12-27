package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.client.domain.event.RegistrationStatus;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;

@DisplayName("PR-1 — EventRegistrationIdentityManager 换代身份与冻结时区契约测试")
class EventRegistrationIdentityManagerTest {

    private static final String SITE_ID = "site-shanghai-01";
    private static final Instant T0 = Instant.parse("2026-12-25T10:00:00.123456789Z");

    @TempDir
    Path tempDir;

    private DriverManagerDataSource dataSource;
    private DataSourceTransactionManager txManager;
    private TransactionTemplate txTemplate;
    private JdbcTemplate jdbc;
    private EventRegistrationIdentityStore store;
    private EventPlatformProperties properties;
    private EventRegistrationIdentityManager manager;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("event-reg-test.db").toAbsolutePath() + "?busy_timeout=10000");

        SqliteSchemaInitializer initializer = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(initializer, "dataSource", dataSource);
        initializer.initSchemaIfEmpty();

        txManager = new DataSourceTransactionManager(dataSource);
        txTemplate = new TransactionTemplate(txManager);
        jdbc = new JdbcTemplate(dataSource);
        store = new EventRegistrationIdentityStore(jdbc);
        properties = new EventPlatformProperties(SITE_ID);
        manager = new EventRegistrationIdentityManager(store, properties, Clock.fixed(T0, ZoneOffset.UTC));
    }

    @Test
    void registrationCannotBindAnIdentityBeforeItsTransactionCommits() {
        String protocol = "GB28181";
        String recorder = "same-recorder";
        manager.syncDeviceRegistration(protocol, recorder, "unchanged", null);
        var writerClock = mock(Clock.class);
        var maintenance = new EventRegistrationIdentityManager(store, properties, writerClock);
        var observerStore = new EventRegistrationIdentityStore(
            new JdbcTemplate(new DriverManagerDataSource(dataSource.getUrl())));
        var receiver = new EventRegistrationIdentityManager(observerStore, properties,
            Clock.fixed(T0.plusSeconds(30), ZoneOffset.UTC));
        for (int step = 1; step <= 3; step++) {
            int action = step;
            Instant start = T0.plusSeconds(step * 5L);
            Instant beforeCommit = start.plusSeconds(1);
            Instant committed = start.plusSeconds(2);
            org.mockito.Mockito.when(writerClock.instant()).thenReturn(start);
            txTemplate.executeWithoutResult(tx -> {
                if (action == 1) {
                    maintenance.rotateDeviceRegistration(protocol, recorder, null, null).orElseThrow();
                } else if (action == 2) {
                    maintenance.syncChannelRegistration(protocol, recorder, "channel", "camera");
                } else {
                    var parent = maintenance.currentSnapshot(protocol, recorder).orElseThrow().device();
                    maintenance.freezeDeviceTimeZone(parent.registrationId(), ZoneId.of("Asia/Shanghai"));
                }
                org.mockito.Mockito.when(writerClock.instant()).thenReturn(committed);
            });
            // The delayed callback runs after commit, on an independently constructed reader.
            assertTrue(receiver.currentSnapshotAt(protocol, recorder, beforeCommit).isEmpty(), "queued " + step);
            assertTrue(receiver.currentSnapshotAt(protocol, recorder, committed).isEmpty(), "equal " + step);
            var fresh = receiver.currentSnapshotAt(protocol, recorder, committed.plusSeconds(1)).orElseThrow();
            assertEquals(manager.currentSnapshot(protocol, recorder).orElseThrow(), fresh);
            assertEquals(step == 1 ? 0 : 1, fresh.channels().size());
        }
    }

    @Test
    void siteIdValidationFailsClosedWhenUnsetBlankOrInvalid() {
        for (String invalid : new String[] {
            null, "", "   ", " leading", "trailing ", "-starts-with-dash", ".starts-with-dot",
            "site/slash", "site space", "site\u0000nul", "a".repeat(129)
        }) {
            EventPlatformProperties badProps = new EventPlatformProperties(invalid);
            EventRegistrationIdentityManager badMgr = new EventRegistrationIdentityManager(
                store, badProps, Clock.fixed(T0, ZoneOffset.UTC));
            assertTrue(badMgr.currentSiteId().isEmpty(), "must reject invalid siteId: " + invalid);
            assertTrue(badMgr.resolveCurrentEventSource("GB28181", "34020000001320000001", null).isEmpty());
            assertTrue(badMgr.resolveEventSource("34020000001320000001", null, "a".repeat(32), null).isEmpty());
            assertFalse(badMgr.verifyActiveRegistration("a".repeat(32), null, 1L));
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> badMgr.syncDeviceRegistration("GB28181", "34020000001320000001", "fp-1", null));
            assertEquals("REGISTRATION_IDENTITY_UNAVAILABLE", ex.getMessage());
            // Non-breaking CRUD hook skips silently when siteId is not configured.
            badMgr.syncDeviceRegistrationIfConfigured("GB28181", "34020000001320000001", "fp-1", null);
            badMgr.markDeviceDeletedIfConfigured("GB28181", "34020000001320000001");
        }

        // Valid 128-char boundary siteId must be accepted.
        String maxValid = "S" + "a0_.:-".repeat(21) + "Z";
        assertEquals(128, maxValid.length());
        assertEquals(Optional.of(maxValid), new EventPlatformProperties(maxValid).validatedSiteId());
    }

    @Test
    void currentSubscriptionIsFailClosedUntilPr7() {
        assertTrue(manager.currentSubscription("a".repeat(32)).isEmpty());
        assertTrue(manager.currentSubscription(null).isEmpty());
    }

    @Test
    void explicitJavaUtcAndLegacyZResolveAsTheSameNamedUtcGeneration() {
        var parent = manager.syncDeviceRegistration("GB28181", "dev-01", "fp", ZoneOffset.UTC);
        assertEquals(ZoneId.of("UTC"), parent.deviceTimeZone());
        jdbc.update("UPDATE tb_device_registration_identity SET time_zone='Z' WHERE registration_id=?", parent.registrationId());
        assertEquals(parent, manager.resolveCurrentEventSource("GB28181", "dev-01", null).orElseThrow());
        assertEquals(parent, manager.freezeDeviceTimeZone(parent.registrationId(), ZoneId.of("UTC")));
        assertEquals(parent, manager.syncDeviceRegistration("GB28181", "dev-01", "fp", ZoneOffset.UTC));
    }

    @Test
    void replacementDoesNotReuseACachedCatalogUntilChannelOwnershipIsConfirmed() {
        manager.syncDeviceRegistration("GB28181", "dev-01", "fp", ZoneId.of("UTC"));
        var old = manager.syncChannelRegistration("GB28181", "dev-01", "ch-01", "catalog-id");
        var replacement = manager.rotateDeviceRegistration("GB28181", "dev-01", "fp", null).orElseThrow();

        // A regular metadata update carries neither the generation nor proof of current ownership.
        manager.syncChannelRegistrationForDeviceIfConfigured("dev-01", "ch-01", "catalog-id");
        assertTrue(manager.currentSnapshot("GB28181", "dev-01").orElseThrow().channels().isEmpty());
        assertFalse(manager.verifyActiveRegistration(old.registrationId(), old.channelRegistrationId(), old.authVersion()));
        assertNull(replacement.deviceTimeZone());

        var confirmed = manager.syncChannelRegistration("GB28181", "dev-01", "ch-01", "catalog-id");
        assertNotEquals(old.channelRegistrationId(), confirmed.channelRegistrationId());
        assertEquals(replacement.registrationId(), confirmed.registrationId());
        manager.syncChannelRegistrationForDeviceIfConfigured("dev-01", "ch-01", "catalog-id");
        assertEquals(confirmed, manager.resolveCurrentEventSource("GB28181", "dev-01", "ch-01").orElseThrow());
    }

    @Test
    void deviceRegistrationKeepsIdOnSameFingerprintAndRotatesWithChildChannelsOnEndpointChange() {
        ResolvedEventSource gen1 = manager.syncDeviceRegistration("GB28181", "dev-01", "ep-v1", ZoneId.of("Asia/Shanghai"));
        assertEquals(SITE_ID, gen1.siteId());
        assertEquals("GB28181", gen1.protocol());
        assertEquals("dev-01", gen1.deviceId());
        assertNull(gen1.channelId());
        assertNull(gen1.channelRegistrationId());
        assertEquals(32, gen1.registrationId().length());
        assertEquals(1L, gen1.authVersion());
        assertEquals(ZoneId.of("Asia/Shanghai"), gen1.deviceTimeZone());
        assertEquals(RegistrationStatus.ACTIVE, gen1.status());

        // Same endpoint fingerprint (e.g. rename/keepalive) must keep registrationId and authVersion.
        ResolvedEventSource same = manager.syncDeviceRegistration("GB28181", "dev-01", "ep-v1", null);
        assertEquals(gen1.registrationId(), same.registrationId());
        assertEquals(1L, same.authVersion());
        assertEquals(ZoneId.of("Asia/Shanghai"), same.deviceTimeZone());

        // Register a channel under gen1.
        ResolvedEventSource ch1 = manager.syncChannelRegistration("GB28181", "dev-01", "ch-01", "ch-fp-1");
        assertEquals(gen1.registrationId(), ch1.registrationId());
        assertEquals("ch-01", ch1.channelId());
        assertEquals(32, ch1.channelRegistrationId().length());
        assertEquals(1L, ch1.authVersion());
        assertTrue(manager.verifyActiveRegistration(gen1.registrationId(), ch1.channelRegistrationId(), 1L));

        // Same channel fingerprint must keep channelRegistrationId.
        ResolvedEventSource ch1Same = manager.syncChannelRegistration("GB28181", "dev-01", "ch-01", "ch-fp-1");
        assertEquals(ch1.channelRegistrationId(), ch1Same.channelRegistrationId());

        // Changing device endpoint fingerprint atomically retires gen1 + ch1 and mints gen2.
        ResolvedEventSource gen2 = manager.syncDeviceRegistration("GB28181", "dev-01", "ep-v2", null);
        assertNotEquals(gen1.registrationId(), gen2.registrationId());
        assertEquals(RegistrationStatus.ACTIVE, gen2.status());
        assertEquals(ZoneId.of("Asia/Shanghai"), gen2.deviceTimeZone());

        // Old generation and child channel are RETIRED, never deleted, and fail active verification.
        assertFalse(manager.verifyActiveRegistration(gen1.registrationId(), null, 1L));
        assertFalse(manager.verifyActiveRegistration(gen1.registrationId(), ch1.channelRegistrationId(), 1L));
        assertTrue(manager.verifyActiveRegistration(gen2.registrationId(), null, 1L));

        ResolvedEventSource historicalDevice = manager.resolveEventSource("dev-01", null, gen1.registrationId(), null).orElseThrow();
        assertEquals(RegistrationStatus.RETIRED, historicalDevice.status());
        ResolvedEventSource historicalChannel = manager.resolveEventSource(
            "dev-01", "ch-01", gen1.registrationId(), ch1.channelRegistrationId()).orElseThrow();
        assertEquals(RegistrationStatus.RETIRED, historicalChannel.status());

        // Current source for ch-01 is empty until re-registered under gen2.
        assertTrue(manager.resolveCurrentEventSource("GB28181", "dev-01", "ch-01").isEmpty());
        ResolvedEventSource ch2 = manager.syncChannelRegistration("GB28181", "dev-01", "ch-01", "ch-fp-1");
        assertEquals(gen2.registrationId(), ch2.registrationId());
        assertNotEquals(ch1.channelRegistrationId(), ch2.channelRegistrationId());
    }

    @Test
    void deletePreservesHistoricalRowsAndReregistrationMintsNewGenerations() {
        ResolvedEventSource dev1 = manager.syncDeviceRegistration("GB28181", "dev-reuse", "fp-a", null);
        ResolvedEventSource ch1 = manager.syncChannelRegistration("GB28181", "dev-reuse", "ch-reuse", "ch-a");

        // Channel delete marks DELETED (row preserved); re-add mints new channelRegistrationId.
        manager.markChannelDeleted("GB28181", "dev-reuse", "ch-reuse");
        assertTrue(manager.resolveCurrentEventSource("GB28181", "dev-reuse", "ch-reuse").isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            manager.resolveEventSource("dev-reuse", "ch-reuse", dev1.registrationId(), ch1.channelRegistrationId())
                .orElseThrow().status());

        ResolvedEventSource ch2 = manager.syncChannelRegistration("GB28181", "dev-reuse", "ch-reuse", "ch-a");
        assertNotEquals(ch1.channelRegistrationId(), ch2.channelRegistrationId());
        assertEquals(RegistrationStatus.ACTIVE, ch2.status());

        // Device delete marks device and active child channel DELETED (rows preserved).
        manager.markDeviceDeleted("GB28181", "dev-reuse");
        assertTrue(manager.resolveCurrentEventSource("GB28181", "dev-reuse", null).isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            manager.resolveEventSource("dev-reuse", null, dev1.registrationId(), null).orElseThrow().status());
        assertEquals(RegistrationStatus.DELETED,
            manager.resolveEventSource("dev-reuse", "ch-reuse", dev1.registrationId(), ch2.channelRegistrationId())
                .orElseThrow().status());

        // Re-registering same deviceId mints a brand-new registrationId (E27).
        ResolvedEventSource dev2 = manager.syncDeviceRegistration("GB28181", "dev-reuse", "fp-a", null);
        assertNotEquals(dev1.registrationId(), dev2.registrationId());
        assertEquals(2, store.findAllDevices(SITE_ID, "GB28181", "dev-reuse").size());
    }

    @Test
    void freezeDeviceTimeZoneFreezesInPlaceFromNullAndRotatesOnDifferentZone() {
        ResolvedEventSource dev1 = manager.syncDeviceRegistration("ONVIF", "onvif-cam-1", "fp-onvif", null);
        assertNull(dev1.deviceTimeZone());
        assertEquals(1L, dev1.authVersion());

        ResolvedEventSource ch1 = manager.syncChannelRegistration("ONVIF", "onvif-cam-1", "ch-1", "ch-fp");
        assertEquals(1L, ch1.authVersion());

        // First freeze from NULL updates in-place and increments authVersion (old version rejected).
        ResolvedEventSource frozen = manager.freezeDeviceTimeZone(dev1.registrationId(), ZoneId.of("Asia/Tokyo"));
        assertEquals(dev1.registrationId(), frozen.registrationId());
        assertEquals(ZoneId.of("Asia/Tokyo"), frozen.deviceTimeZone());
        assertEquals(2L, frozen.authVersion());
        assertFalse(manager.verifyActiveRegistration(dev1.registrationId(), null, 1L));
        assertTrue(manager.verifyActiveRegistration(dev1.registrationId(), null, 2L));
        // Channel effective authVersion also reflects parent device authVersion bump.
        assertFalse(manager.verifyActiveRegistration(dev1.registrationId(), ch1.channelRegistrationId(), 1L));
        assertTrue(manager.verifyActiveRegistration(dev1.registrationId(), ch1.channelRegistrationId(), 2L));

        // Freezing to the exact same zone is an idempotent no-op.
        ResolvedEventSource idempotent = manager.freezeDeviceTimeZone(dev1.registrationId(), ZoneId.of("Asia/Tokyo"));
        assertEquals(dev1.registrationId(), idempotent.registrationId());
        assertEquals(2L, idempotent.authVersion());

        // Freezing to a DIFFERENT zone rotates generation and preserves Asia/Tokyo on the retired generation.
        ResolvedEventSource rotated = manager.freezeDeviceTimeZone(dev1.registrationId(), ZoneId.of("UTC"));
        assertNotEquals(dev1.registrationId(), rotated.registrationId());
        assertEquals(ZoneId.of("UTC"), rotated.deviceTimeZone());
        assertEquals(1L, rotated.authVersion());

        ResolvedEventSource retired = manager.resolveEventSource("onvif-cam-1", null, dev1.registrationId(), null).orElseThrow();
        assertEquals(RegistrationStatus.RETIRED, retired.status());
        assertEquals(ZoneId.of("Asia/Tokyo"), retired.deviceTimeZone());
        assertEquals(RegistrationStatus.RETIRED,
            manager.resolveEventSource("onvif-cam-1", "ch-1", dev1.registrationId(), ch1.channelRegistrationId())
                .orElseThrow().status());

        assertThrows(IllegalArgumentException.class, () -> manager.freezeDeviceTimeZone(rotated.registrationId(), null));
        assertThrows(IllegalStateException.class, () -> manager.freezeDeviceTimeZone(dev1.registrationId(), ZoneId.of("Europe/London")));
    }

    @Test
    void resolveEventSourceEnforcesStrictChannelPairingBlankIdsAndCrossDeviceIsolation() {
        ResolvedEventSource devA = manager.syncDeviceRegistration("GB28181", "dev-pair-a", "fp-a", null);
        ResolvedEventSource chA = manager.syncChannelRegistration("GB28181", "dev-pair-a", "ch-1", "cfp-a");
        ResolvedEventSource devB = manager.syncDeviceRegistration("GB28181", "dev-pair-b", "fp-b", null);
        ResolvedEventSource chB = manager.syncChannelRegistration("GB28181", "dev-pair-b", "ch-1", "cfp-b");

        // Mismatched null/non-null channelId vs channelRegistrationId rejected.
        assertTrue(manager.resolveEventSource("dev-pair-a", "ch-1", devA.registrationId(), null).isEmpty());
        assertTrue(manager.resolveEventSource("dev-pair-a", null, devA.registrationId(), chA.channelRegistrationId()).isEmpty());
        // Blank channelId rejected.
        assertTrue(manager.resolveEventSource("dev-pair-a", "   ", devA.registrationId(), chA.channelRegistrationId()).isEmpty());
        assertTrue(manager.resolveEventSource("dev-pair-a", "", devA.registrationId(), chA.channelRegistrationId()).isEmpty());
        // Cross-device channelRegistrationId rejected (chB belongs to devB, not devA).
        assertTrue(manager.resolveEventSource("dev-pair-a", "ch-1", devA.registrationId(), chB.channelRegistrationId()).isEmpty());
        assertTrue(manager.resolveEventSource("dev-pair-b", "ch-1", devB.registrationId(), chA.channelRegistrationId()).isEmpty());
        // Wrong deviceId or channelId rejected.
        assertTrue(manager.resolveEventSource("other-dev", null, devA.registrationId(), null).isEmpty());
        assertTrue(manager.resolveEventSource("dev-pair-a", "other-ch", devA.registrationId(), chA.channelRegistrationId()).isEmpty());
        // Exact match succeeds.
        assertTrue(manager.resolveEventSource("dev-pair-a", "ch-1", devA.registrationId(), chA.channelRegistrationId()).isPresent());
        assertTrue(manager.resolveEventSource("dev-pair-b", "ch-1", devB.registrationId(), chB.channelRegistrationId()).isPresent());
    }

    @Test
    void sqliteConstraintsEnforceUniqueActiveSlotStatusAndForeignKey() throws SQLException {
        ResolvedEventSource dev = manager.syncDeviceRegistration("GB28181", "dev-ck", "fp-1", null);
        String ts = "2026-12-25T10:00:00.000000000Z";
        String fp = "f".repeat(64);
        // Second ACTIVE row for same (site_id, protocol, device_id) violates uq_dri_active.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_device_registration_identity (
                registration_id, site_id, protocol, device_id, endpoint_fingerprint,
                time_zone, status, auth_version, created_at, updated_at, retired_at
            ) VALUES (?, ?, 'GB28181', 'dev-ck', ?, NULL, 'ACTIVE', 1, ?, ?, NULL)
            """, "b".repeat(32), SITE_ID, fp, ts, ts));
        // ACTIVE row with non-null retired_at violates ck_dri_status.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_device_registration_identity (
                registration_id, site_id, protocol, device_id, endpoint_fingerprint,
                time_zone, status, auth_version, created_at, updated_at, retired_at
            ) VALUES (?, ?, 'GB28181', 'dev-ck-2', ?, NULL, 'ACTIVE', 1, ?, ?, ?)
            """, "c".repeat(32), SITE_ID, fp, ts, ts, ts));
        // RETIRED row with null retired_at violates ck_dri_status.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO tb_device_registration_identity (
                registration_id, site_id, protocol, device_id, endpoint_fingerprint,
                time_zone, status, auth_version, created_at, updated_at, retired_at
            ) VALUES (?, ?, 'GB28181', 'dev-ck-3', ?, NULL, 'RETIRED', 1, ?, ?, NULL)
            """, "d".repeat(32), SITE_ID, fp, ts, ts));

        // Verify fk_cri_device with PRAGMA foreign_keys = ON outside any transaction.
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA foreign_keys = ON");
            try (var rs = stmt.executeQuery("PRAGMA foreign_keys")) {
                assertTrue(rs.next() && rs.getInt(1) == 1);
            }
            // Non-existent parent registration_id must violate fk_cri_device.
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                "INSERT INTO tb_channel_registration_identity ("
                    + "channel_registration_id, site_id, registration_id, protocol, device_id, channel_id, "
                    + "channel_fingerprint, status, auth_version, created_at, updated_at, retired_at"
                    + ") VALUES ('" + "e".repeat(32) + "', '" + SITE_ID + "', '" + "9".repeat(32)
                    + "', 'GB28181', 'dev-ck', 'ch-orphan', '" + fp + "', 'ACTIVE', 1, '" + ts + "', '" + ts + "', NULL)"));
            // Existing parent registration_id with mismatched protocol must also violate composite fk_cri_device.
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                "INSERT INTO tb_channel_registration_identity ("
                    + "channel_registration_id, site_id, registration_id, protocol, device_id, channel_id, "
                    + "channel_fingerprint, status, auth_version, created_at, updated_at, retired_at"
                    + ") VALUES ('" + "e".repeat(32) + "', '" + SITE_ID + "', '" + dev.registrationId()
                    + "', 'ONVIF', 'dev-ck', 'ch-wrong-proto', '" + fp + "', 'ACTIVE', 1, '" + ts + "', '" + ts + "', NULL)"));
        }
        assertTrue(manager.verifyActiveRegistration(dev.registrationId(), null, 1L));
    }

    @Test
    void transactionRollbackRestoresDeviceAndChannelGenerationsOnMidRotationFailure() {
        ResolvedEventSource gen1 = manager.syncDeviceRegistration("GB28181", "dev-tx", "fp-1", null);
        ResolvedEventSource ch1 = manager.syncChannelRegistration("GB28181", "dev-tx", "ch-tx", "ch-fp-1");

        // 1. Outer transaction rollback must restore gen1 and ch1 as ACTIVE.
        txTemplate.executeWithoutResult(status -> {
            ResolvedEventSource rotated = manager.syncDeviceRegistration("GB28181", "dev-tx", "fp-2", null);
            assertNotEquals(gen1.registrationId(), rotated.registrationId());
            status.setRollbackOnly();
        });
        assertEquals(gen1.registrationId(),
            manager.resolveCurrentEventSource("GB28181", "dev-tx", null).orElseThrow().registrationId());
        assertEquals(ch1.channelRegistrationId(),
            manager.resolveCurrentEventSource("GB28181", "dev-tx", "ch-tx").orElseThrow().channelRegistrationId());

        // 2. Mid-rotation failure (aborting new generation INSERT after retiring old rows) must roll back completely.
        jdbc.execute("""
            CREATE TRIGGER abort_new_device_reg BEFORE INSERT ON tb_device_registration_identity
            BEGIN SELECT RAISE(ABORT, 'synthetic mid-rotation insert failure'); END;
            """);
        assertThrows(DataAccessException.class, () -> txTemplate.executeWithoutResult(
            status -> manager.syncDeviceRegistration("GB28181", "dev-tx", "fp-3", null)));
        jdbc.execute("DROP TRIGGER abort_new_device_reg");

        assertTrue(manager.verifyActiveRegistration(gen1.registrationId(), ch1.channelRegistrationId(), 1L));
        assertEquals(1, store.findAllDevices(SITE_ID, "GB28181", "dev-tx").size());
    }

    @Test
    void onvifDeviceAndCredentialManagerHooksRotateAtomicallyAndRollBackOnFailure() {
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.13-onvif-credential-rules.sql")
        ).execute(dataSource);

        DeviceManager mockDeviceManager = mock(DeviceManager.class);
        OnvifDeviceManager onvifDeviceManager = new OnvifDeviceManager(new OnvifDeviceStore(jdbc), mockDeviceManager);
        ReflectionTestUtils.setField(onvifDeviceManager, "eventRegistrations", manager);

        OnvifCredentialManager credentialManager = new OnvifCredentialManager(new OnvifCredentialStore(jdbc), txManager);
        ReflectionTestUtils.setField(credentialManager, "eventRegistrations", manager);

        // Create ONVIF camera -> mints registration gen1.
        OnvifDeviceManager.Registration cam = onvifDeviceManager.save(null, "Front Gate", "node-1", "http://192.168.1.10/onvif/device_service");
        String deviceId = "onvif-" + cam.id();
        ResolvedEventSource gen1 = manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();

        // Rename label only -> keeps gen1!
        onvifDeviceManager.save(cam.id(), "Front Gate Renamed", "node-1", "http://192.168.1.10/onvif/device_service");
        assertEquals(gen1.registrationId(),
            manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow().registrationId());

        // Change endpoint/node -> rotates to gen2!
        onvifDeviceManager.save(cam.id(), "Front Gate Renamed", "node-2", "http://192.168.1.11/onvif/device_service");
        ResolvedEventSource gen2 = manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();
        assertNotEquals(gen1.registrationId(), gen2.registrationId());

        // Initial trust enrollment keeps gen2; replacing trust with different serial rotates to gen3.
        credentialManager.replaceTrust(new OnvifCredentialManager.Trust(
            cam.id(), "node-2", "http://192.168.1.11/onvif/device_service", "Hikvision", "SN-001"));
        assertEquals(gen2.registrationId(),
            manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow().registrationId());

        credentialManager.replaceTrust(new OnvifCredentialManager.Trust(
            cam.id(), "node-2", "http://192.168.1.11/onvif/device_service", "Hikvision", "SN-002"));
        ResolvedEventSource gen3 = manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();
        assertNotEquals(gen2.registrationId(), gen3.registrationId());

        // Creating a new credential rule (create=true) can rebind existing ONVIF cameras -> rotates to gen4!
        OnvifCredentialManager.Rule rule = new OnvifCredentialManager.Rule("rule-1", "Default", "node-2", "192.168.1.0/24", "Hikvision");
        credentialManager.save(new OnvifCredentialManager.SealedRule(rule, "enc-user-1", "enc-pass-1"), true);
        ResolvedEventSource gen4 = manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();
        assertNotEquals(gen3.registrationId(), gen4.registrationId());

        // Label-only rule edit keeps gen4; password change rotates to gen5.
        OnvifCredentialManager.Rule renamedRule = new OnvifCredentialManager.Rule("rule-1", "Default Renamed", "node-2", "192.168.1.0/24", "Hikvision");
        credentialManager.save(new OnvifCredentialManager.SealedRule(renamedRule, "enc-user-1", "enc-pass-1"), false);
        assertEquals(gen4.registrationId(),
            manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow().registrationId());

        credentialManager.save(new OnvifCredentialManager.SealedRule(renamedRule, "enc-user-1", "enc-pass-2"), false);
        ResolvedEventSource gen5 = manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();
        assertNotEquals(gen4.registrationId(), gen5.registrationId());

        // Mid-rotation failure during save(create=true) rolls back rule insert atomically (TX-01).
        jdbc.execute("""
            CREATE TRIGGER abort_onvif_rot BEFORE INSERT ON tb_device_registration_identity
            BEGIN SELECT RAISE(ABORT, 'synthetic credential rotation failure'); END;
            """);
        OnvifCredentialManager.Rule rule2 = new OnvifCredentialManager.Rule("rule-2", "Narrow", "node-2", "192.168.1.11/32", "Hikvision");
        assertThrows(DataAccessException.class,
            () -> credentialManager.save(new OnvifCredentialManager.SealedRule(rule2, "u2", "p2"), true));
        assertTrue(credentialManager.find("rule-2").isEmpty(), "failed rotation must roll back rule insert");
        assertEquals(gen5.registrationId(),
            manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow().registrationId());

        // Mid-rotation failure during delete(id) rolls back rule delete atomically (TX-01).
        assertThrows(DataAccessException.class, () -> credentialManager.delete("rule-1"));
        assertTrue(credentialManager.find("rule-1").isPresent(), "failed rotation must roll back rule delete");
        assertEquals(gen5.registrationId(),
            manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow().registrationId());
        jdbc.execute("DROP TRIGGER abort_onvif_rot");

        // Deleting credential rule succeeds and rotates ONVIF registration to gen6.
        assertTrue(credentialManager.delete("rule-1"));
        ResolvedEventSource gen6 = manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();
        assertNotEquals(gen5.registrationId(), gen6.registrationId());

        // Deleting camera marks gen6 DELETED (row preserved for historical readback).
        onvifDeviceManager.delete(cam.id());
        assertTrue(manager.resolveCurrentEventSource("ONVIF", deviceId, null).isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            manager.resolveEventSource(deviceId, null, gen6.registrationId(), null).orElseThrow().status());
    }

    @Test
    void disabledSiteInvalidationIsAtomicAndLeavesOtherProtocolsAndHistoryAlone() {
        var old = manager.syncDeviceRegistration("GB28181", "fenced", "first", ZoneId.of("UTC"));
        var active = manager.syncDeviceRegistration("GB28181", "fenced", "second", null);
        var channel = manager.syncChannelRegistration("GB28181", "fenced", "c", "fp");
        var other = manager.syncDeviceRegistration("ONVIF", "fenced", "unrelated", null);
        var original = store.findDeviceByRegistrationId(SITE_ID, old.registrationId()).orElseThrow();
        var changes = new java.util.ArrayList<EventRegistrationChanged>();
        manager.setApplicationEventPublisher(payload -> changes.add((EventRegistrationChanged) payload));
        properties.setSiteId(null);
        txTemplate.executeWithoutResult(tx -> {
            manager.markDeviceDeletedIfConfigured("GB28181", "fenced");
            assertTrue(store.findActiveDevice(SITE_ID, "GB28181", "fenced").isEmpty());
            assertTrue(store.findActiveChannel(SITE_ID, active.registrationId(), "c").isEmpty());
            assertTrue(changes.isEmpty());
            tx.setRollbackOnly();
        });
        assertTrue(changes.isEmpty());
        assertEquals(active.registrationId(), store.findActiveDevice(SITE_ID, "GB28181", "fenced").orElseThrow().registrationId());
        assertEquals(channel.channelRegistrationId(),
            store.findActiveChannel(SITE_ID, active.registrationId(), "c").orElseThrow().channelRegistrationId());

        txTemplate.executeWithoutResult(tx -> {
            manager.markDeviceDeletedIfConfigured("GB28181", "fenced");
            manager.markDeviceDeletedIfConfigured("GB28181", "fenced");
            assertTrue(changes.isEmpty());
        });
        assertEquals(1, changes.size());
        assertEquals(active.registrationId(), changes.get(0).registrationId());
        assertEquals(original, store.findDeviceByRegistrationId(SITE_ID, old.registrationId()).orElseThrow());
        properties.setSiteId(SITE_ID);
        assertEquals(other, manager.resolveCurrentEventSource("ONVIF", "fenced", null).orElseThrow());
        assertEquals(RegistrationStatus.DELETED, manager.resolveEventSource("fenced", "c",
            active.registrationId(), channel.channelRegistrationId()).orElseThrow().status());
    }

    @Test
    void disabledSiteCrudStillSupportsLegacyDatabasesWithoutRegistrationTables() {
        var legacy = new DriverManagerDataSource("jdbc:sqlite:" + tempDir.resolve("legacy.db"));
        var db = new JdbcTemplate(legacy);
        db.execute("CREATE TABLE tbXdeviceXregistrationXidentity (id INTEGER)");
        var disabled = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db), new EventPlatformProperties());
        disabled.syncDeviceRegistrationIfConfigured("GB28181", "old", "endpoint", null);
        disabled.markChannelDeletedForDeviceIfConfigured("old", "c");
        disabled.markDeviceDeletedIfConfigured("GB28181", "old");
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE type='table'", Integer.class));
    }

    @Test
    void configuredSiteCannotAdoptAnotherSitesAssetsAndNoCrudHookWritesUnderWrongSite() {
        ResolvedEventSource owned = manager.syncDeviceRegistration("GB28181", "fenced", "fp", null);
        properties.setSiteId("site-reassigned");
        manager.syncDeviceRegistrationIfConfigured("GB28181", "fenced", "fp", null);
        assertTrue(manager.currentSiteId().isEmpty());
        assertTrue(store.findAllDevices("site-reassigned", "GB28181", "fenced").isEmpty());
        assertThrows(IllegalStateException.class, () -> manager.syncDeviceRegistration("GB28181", "other", "fp", null));
        properties.setSiteId(SITE_ID);
        assertEquals(owned, manager.resolveCurrentEventSource("GB28181", "fenced", null).orElseThrow());
    }

    @Test
    void replacementAndFirstTimeZoneFreezeRequireAnExplicitIanaZone() {
        ResolvedEventSource first = manager.syncDeviceRegistration("GB28181", "frozen", "fp-1", null);
        assertThrows(IllegalArgumentException.class, () ->
            manager.freezeDeviceTimeZone(first.registrationId(), ZoneId.of("+08:00")));
        ResolvedEventSource frozen = manager.freezeDeviceTimeZone(first.registrationId(), ZoneId.of("Asia/Shanghai"));
        ResolvedEventSource replaced = manager.rotateDeviceRegistration("GB28181", "frozen", "fp-2", null).orElseThrow();
        assertNotEquals(frozen.registrationId(), replaced.registrationId());
        assertNull(replaced.deviceTimeZone(), "a replacement must confirm its own zone");
        assertEquals(frozen.deviceTimeZone(),
            manager.resolveEventSource("frozen", null, frozen.registrationId(), null).orElseThrow().deviceTimeZone());
    }

    @Test
    void ambiguousChannelOwnershipDoesNotMintAnIdentityForEveryProtocol() {
        manager.syncDeviceRegistration("GB28181", "ambiguous", "fp1", null);
        manager.syncDeviceRegistration("ONVIF", "ambiguous", "fp2", null);
        manager.syncChannelRegistrationForDeviceIfConfigured("ambiguous", "camera", "fp");
        assertTrue(manager.resolveCurrentEventSource("GB28181", "ambiguous", "camera").isEmpty());
        assertTrue(manager.resolveCurrentEventSource("ONVIF", "ambiguous", "camera").isEmpty());
    }

    @Test
    void snapshotAndChangeSignalsFollowTheCommittedParentAndChildren() {
        var changes = new java.util.ArrayList<EventRegistrationChanged>();
        manager.setApplicationEventPublisher(payload -> changes.add((EventRegistrationChanged) payload));
        txTemplate.executeWithoutResult(tx -> {
            manager.syncDeviceRegistration("GB28181", "parent", "fp", null);
            manager.syncChannelRegistration("GB28181", "parent", "b", "fp-b");
            manager.syncChannelRegistration("GB28181", "parent", "a", "fp-a");
            assertTrue(changes.isEmpty());
        });
        var snapshot = manager.currentSnapshot("GB28181", "parent").orElseThrow();
        assertEquals(java.util.List.of("a", "b"), snapshot.channels().stream().map(ResolvedEventSource::channelId).toList());
        assertThrows(UnsupportedOperationException.class, snapshot.channels()::clear);
        assertEquals(3, changes.size());
        assertEquals("a", changes.get(2).channelId());
        changes.clear();
        var a = snapshot.channels().get(0);
        txTemplate.executeWithoutResult(tx -> {
            assertEquals(a, manager.resolveEventSourceForUpdate("parent", "a", a.registrationId(),
                a.channelRegistrationId()).orElseThrow());
            assertTrue(manager.resolveEventSourceForUpdate("parent", "b", a.registrationId(),
                a.channelRegistrationId()).isEmpty());
            manager.freezeDeviceTimeZone(a.registrationId(), ZoneId.of("Asia/Tokyo"));
            manager.markChannelDeleted("GB28181", "parent", "b");
            tx.setRollbackOnly();
        });
        assertTrue(changes.isEmpty());
        assertEquals(snapshot, manager.currentSnapshot("GB28181", "parent").orElseThrow());
        txTemplate.executeWithoutResult(tx -> {
            manager.syncDeviceRegistration("GB28181", "parent", "fp", null);
            manager.syncChannelRegistration("GB28181", "parent", "a", "fp-a");
            manager.freezeDeviceTimeZone(a.registrationId(), ZoneId.of("Asia/Tokyo"));
            manager.markChannelDeleted("GB28181", "parent", "b");
        });
        assertEquals(2, changes.size());
        assertEquals(a.registrationId(), changes.get(0).registrationId());
        assertNull(changes.get(0).channelId());
        assertEquals(snapshot.channels().get(1).channelRegistrationId(), changes.get(1).channelRegistrationId());
        var current = manager.currentSnapshot("GB28181", "parent").orElseThrow();
        assertEquals(1, current.channels().size());
        assertEquals(2, current.channels().get(0).authVersion());
        txTemplate.executeWithoutResult(tx -> manager.rotateDeviceRegistration("GB28181", "parent", null, null));
        assertEquals(a.registrationId(), changes.get(2).registrationId());
        assertTrue(manager.currentSnapshot("GB28181", "parent").orElseThrow().channels().isEmpty());
        assertEquals(1, current.channels().size(), "the old immutable snapshot must never change");
    }

    @Test
    void liveCredentialOrPhysicalReplacementMustNotAcquireTheOldTimeZone() {
        String original = EventRegistrationIdentityManager.fingerprint("serial-1");
        manager.syncDeviceRegistrationIfConfigured("GB28181", "cam-live", original, ZoneId.of("Asia/Tokyo"));
        ResolvedEventSource first = manager.resolveCurrentEventSource("GB28181", "cam-live", null).orElseThrow();
        manager.syncDeviceRegistrationIfConfigured("GB28181", "cam-live", original, null);
        assertEquals(first, manager.resolveCurrentEventSource("GB28181", "cam-live", null).orElseThrow());
        String replacement = EventRegistrationIdentityManager.fingerprint("serial-2");
        manager.syncDeviceRegistrationIfConfigured("GB28181", "cam-live", replacement, null);
        ResolvedEventSource second = manager.resolveCurrentEventSource("GB28181", "cam-live", null).orElseThrow();
        assertNotEquals(first.registrationId(), second.registrationId());
        assertNull(second.deviceTimeZone());
        assertEquals(ZoneId.of("Asia/Tokyo"),
            manager.resolveEventSource("cam-live", null, first.registrationId(), null).orElseThrow().deviceTimeZone());
    }

    @Test
    void batchSavepointRollbacksPreserveOnlyCommittedInvalidations() {
        var changes = new java.util.ArrayList<EventRegistrationChanged>();
        manager.setApplicationEventPublisher(payload -> changes.add((EventRegistrationChanged) payload));
        txTemplate.executeWithoutResult(tx -> {
            manager.syncDeviceRegistration("GB28181", "parent", "fp", null);
            Object savepoint = tx.createSavepoint();
            manager.syncChannelRegistration("GB28181", "parent", "b", "fp-b");
            tx.rollbackToSavepoint(savepoint);
            tx.releaseSavepoint(savepoint);
            manager.syncChannelRegistration("GB28181", "parent", "a", "fp-a");
        });
        assertEquals(2, changes.size());
        assertNull(changes.get(0).channelId());
        assertEquals("a", changes.get(1).channelId());
        assertTrue(manager.resolveCurrentEventSource("GB28181", "parent", "b").isEmpty());
    }

    @Test
    void writerSnapshotRejectsConcurrentRotationAndCannotCommitUnderTheWrongParent() throws Exception {
        var first = manager.syncDeviceRegistration("GB28181", "fenced", "fp", null);
        var channel = manager.syncChannelRegistration("GB28181", "fenced", "c", "fp-c");
        assertThrows(IllegalStateException.class, () -> manager.resolveEventSourceForUpdate(
            "fenced", "c", first.registrationId(), channel.channelRegistrationId()));
        var eventStore = new io.github.lunasaw.voglander.repository.event.DeviceEventStore(jdbc);
        var competing = new DriverManagerDataSource(dataSource.getUrl().replace("busy_timeout=10000", "busy_timeout=25"));
        var rival = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(new JdbcTemplate(competing)),
            properties, Clock.fixed(T0, ZoneOffset.UTC));
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(competing));
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            eventStore.executeInWriteTransaction(() -> {
                assertEquals(channel, manager.resolveEventSourceForUpdate("fenced", "c",
                    first.registrationId(), channel.channelRegistrationId()).orElseThrow());
                var attempt = worker.submit(() -> assertThrows(DataAccessException.class, () ->
                    transactions.executeWithoutResult(tx -> rival.rotateDeviceRegistration("GB28181", "fenced", "fp2", null))));
                try {
                    var error = attempt.get(5, java.util.concurrent.TimeUnit.SECONDS);
                    assertTrue(error.getMostSpecificCause().getMessage().contains("SQLITE_BUSY"));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                assertTrue(manager.verifyActiveRegistration(first.registrationId(), channel.channelRegistrationId(), 1));
                return null;
            });
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
        transactions.executeWithoutResult(tx -> rival.rotateDeviceRegistration("GB28181", "fenced", "fp2", null));
        assertFalse(manager.verifyActiveRegistration(first.registrationId(), channel.channelRegistrationId(), 1));
        assertTrue(manager.resolveCurrentEventSource("GB28181", "fenced", "c").isEmpty());
    }
}
