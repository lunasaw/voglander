package io.github.lunasaw.voglander.manager.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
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

        jdbc = new JdbcTemplate(dataSource);
        store = new EventRegistrationIdentityStore(jdbc);
        properties = new EventPlatformProperties(SITE_ID);
        manager = new EventRegistrationIdentityManager(store, properties, Clock.fixed(T0, ZoneOffset.UTC));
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
    void resolveEventSourceEnforcesStrictChannelPairingAndBinding() {
        ResolvedEventSource dev = manager.syncDeviceRegistration("GB28181", "dev-pair", "fp-1", null);
        ResolvedEventSource ch = manager.syncChannelRegistration("GB28181", "dev-pair", "ch-1", "cfp-1");

        // Mismatched null/non-null channelId vs channelRegistrationId rejected.
        assertTrue(manager.resolveEventSource("dev-pair", "ch-1", dev.registrationId(), null).isEmpty());
        assertTrue(manager.resolveEventSource("dev-pair", null, dev.registrationId(), ch.channelRegistrationId()).isEmpty());
        // Wrong deviceId or channelId rejected.
        assertTrue(manager.resolveEventSource("other-dev", null, dev.registrationId(), null).isEmpty());
        assertTrue(manager.resolveEventSource("dev-pair", "other-ch", dev.registrationId(), ch.channelRegistrationId()).isEmpty());
        // Exact match succeeds.
        assertTrue(manager.resolveEventSource("dev-pair", "ch-1", dev.registrationId(), ch.channelRegistrationId()).isPresent());
    }

    @Test
    void sqliteConstraintsEnforceUniqueActiveSlotAndStatusInvariants() {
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
        assertTrue(manager.verifyActiveRegistration(dev.registrationId(), null, 1L));
    }

    @Test
    void onvifDeviceAndCredentialManagerHooksPreserveRenameAndRotateOnEndpointTrustOrSecretChange() {
        // Apply ONVIF tables into the same isolated SQLite DB.
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.12-onvif-devices.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.13-onvif-credential-rules.sql")
        ).execute(dataSource);

        DeviceManager mockDeviceManager = mock(DeviceManager.class);
        OnvifDeviceManager onvifDeviceManager = new OnvifDeviceManager(new OnvifDeviceStore(jdbc), mockDeviceManager);
        ReflectionTestUtils.setField(onvifDeviceManager, "eventRegistrations", manager);

        DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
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

        // Credential rule label-only edit keeps gen3; password change rotates to gen4.
        OnvifCredentialManager.Rule rule = new OnvifCredentialManager.Rule("rule-1", "Default", "node-2", "192.168.1.0/24", "Hikvision");
        credentialManager.save(new OnvifCredentialManager.SealedRule(rule, "enc-user-1", "enc-pass-1"), true);
        assertEquals(gen3.registrationId(),
            manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow().registrationId());

        OnvifCredentialManager.Rule renamedRule = new OnvifCredentialManager.Rule("rule-1", "Default Renamed", "node-2", "192.168.1.0/24", "Hikvision");
        credentialManager.save(new OnvifCredentialManager.SealedRule(renamedRule, "enc-user-1", "enc-pass-1"), false);
        assertEquals(gen3.registrationId(),
            manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow().registrationId());

        credentialManager.save(new OnvifCredentialManager.SealedRule(renamedRule, "enc-user-1", "enc-pass-2"), false);
        ResolvedEventSource gen4 = manager.resolveCurrentEventSource("ONVIF", deviceId, null).orElseThrow();
        assertNotEquals(gen3.registrationId(), gen4.registrationId());

        // Deleting camera marks gen4 DELETED (row preserved for historical readback).
        onvifDeviceManager.delete(cam.id());
        assertTrue(manager.resolveCurrentEventSource("ONVIF", deviceId, null).isEmpty());
        assertEquals(RegistrationStatus.DELETED,
            manager.resolveEventSource(deviceId, null, gen4.registrationId(), null).orElseThrow().status());
    }
}
