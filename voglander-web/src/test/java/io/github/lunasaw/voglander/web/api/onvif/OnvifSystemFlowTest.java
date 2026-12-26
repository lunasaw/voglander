package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.onvif.client.EventClient.Notification;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult.Status;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifAlarmManager;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.config.SqliteOnvifSchemaMigrator;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifCredentialStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService;
import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifCollectionFixture;
import io.github.lunasaw.voglander.support.LegacyAlarmFixture;
import io.github.lunasaw.voglander.web.api.event.assembler.DeviceEventWebAssembler;
import io.github.lunasaw.voglander.web.api.event.controller.DeviceEventController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

/** The old alarm mapper, formal collector, registration, ACL and controller share one temporary database. */
class OnvifSystemFlowTest extends OnvifCollectionFixture {
    private static final String PERMISSION = DeviceEventQueryService.REQUIRED_PERMISSION;
    private String bearer;
    private EventResourceAclManager acl;
    private MockMvc http;

    private void web() {
        var user = new UserDTO();
        user.setId(107L);
        user.setUsername("reader");
        user.setStatus(1);
        user.setRoles(List.of());
        user.setPermissions(List.of(PERMISSION));
        String sid = "onvif-reader";
        String token = JwtUtils.generateAccessToken(user.getId(), user.getUsername(), sid, Instant.now());
        bearer = "Bearer " + token;
        var sessions = mock(UserService.class);
        var roles = mock(UserManager.class);
        var auth = mock(AuthService.class);
        when(auth.getUserByToken(token)).thenReturn(user);
        when(auth.hasActiveRolePermission(107L, PERMISSION)).thenReturn(true);
        when(sessions.getUserBySession(107L, sid)).thenReturn(user);
        when(roles.hasActiveRolePermission(107L, PERMISSION)).thenReturn(true);
        acl = new EventResourceAclManager(new EventResourceAclStore(db), sessions, roles, Clock.systemUTC());
        var controller = new DeviceEventController(new DeviceEventQueryService(registry, acl, writer),
            new DeviceEventWebAssembler());
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        Object advised = proxy.getProxy();
        http = standaloneSetup(advised).addInterceptors(new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private JSONObject read(String id, int status) throws Exception {
        var path = "/api/v1/events/" + (id == null ? "page" : id);
        var request = id == null ? post(path).contentType("application/json").content(JSON.toJSONBytes(Map.of())) : get(path);
        var result = http.perform(request.servletPath(path).header("Authorization", bearer)).andReturn().getResponse();
        assertEquals(status, result.getStatus());
        var body = JSON.parseObject(result.getContentAsByteArray());
        if (status != 200) {
            assertNull(body.get("data"));
            return null;
        }
        return body.getJSONObject("data");
    }

    private void assertSameRevision(String id, String revision, String status, Long duration) throws Exception {
        var page = read(null, 200);
        assertEquals(1L, page.getLong("total"));
        var detail = read(id, 200);
        for (var view : List.of(page.getJSONArray("items").getJSONObject(0), detail)) {
            assertEquals(id, view.getString("eventId"));
            assertEquals(revision, view.get("revision"));
            assertEquals(status, view.get("status"));
            assertEquals("ONVIF", view.get("protocol"));
            assertTrue(view.containsKey("durationMs"));
            assertEquals(duration, view.getLong("durationMs"));
        }
    }

    @Test
    void httpTruncatesBothEndpointsAndScopesTheReadAfterLosingAllIntermediateFrames() throws Exception {
        web();
        start();
        String first = "2026-12-26T00:00:00.000999999Z";
        String last = "2026-12-26T00:00:00.001000001Z";
        var activation = send(cell("gate", first, "Changed", "1", "1", "seq-a", "A"));
        assertEquals(Status.ACCEPTED, activation.status(), activation.reason());
        read(null, 403);
        read(activation.eventId(), 404);
        var other = registry.syncDeviceRegistration("ONVIF", "onvif-other", "camera-two", ZoneOffset.UTC);
        var unrelated = acl.grant(PrincipalType.USER, 107L, device.siteId(), ScopeType.DEVICE,
            other.registrationId(), null, Effect.ALLOW);
        String id = activation.eventId();
        assertEquals(0L, read(null, 200).getLong("total"));
        read(id, 404);
        var grant = acl.grant(PrincipalType.USER, 107L, device.siteId(), ScopeType.DEVICE,
            device.registrationId(), null, Effect.ALLOW);
        assertSameRevision(id, "1", "ACTIVE", null);
        assertEquals(2L, send(cell("gate", "2026-12-26T00:00:00.001000000Z",
            "Changed", "1", "2", "seq-a", "A")).eventRevision());
        assertEquals(3L, send(cell("gate", last, "Changed", "0", "3", "seq-a", "A")).eventRevision());
        var stored = events.findEventById(id).orElseThrow();
        assertEquals(first, stored.occurredAt());
        assertEquals(last, stored.endedAt());
        assertSameRevision(id, "3", "ENDED", 1L);
        var detail = read(id, 200);
        assertEquals(START.toEpochMilli(), detail.getLong("occurredTime"));
        assertEquals(START.toEpochMilli() + 1, detail.getLong("endedTime"));
        assertEquals(3, published.size());
        assertTrue(acl.revoke(grant));
        assertEquals(0L, read(null, 200).getLong("total"));
        read(id, 404);
        assertTrue(acl.revoke(unrelated));
        read(null, 403);
        read(id, 404);
    }

    @Test
    void reliableOrderWithoutTrustedTimeDoesNotInventDurationOnEitherRead() throws Exception {
        web();
        start();
        acl.grant(PrincipalType.USER, 107L, device.siteId(), ScopeType.DEVICE, device.registrationId(), null, Effect.ALLOW);
        var activation = send(cell("gate", null, "Changed", "1", "1", "seq-a", "A"));
        var end = send(cell("gate", null, "Changed", "0", "2", "seq-a", "A"));
        assertEquals(Status.ACCEPTED, end.status(), end.reason());
        assertSameRevision(activation.eventId(), "2", "ENDED", null);
        var detail = read(activation.eventId(), 200);
        assertEquals("RECEIVED", detail.get("timeSource"));
        assertNull(detail.get("occurredTime"));
        assertNull(detail.get("endedTime"));
        assertEquals(START.toEpochMilli(), detail.getLong("receivedTime"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"endpoint", "node", "trust", "credential"})
    void rotatingARealCameraRejectsThePreviousLeaseAndNeverTransfersReadGrants(String changeKind) throws Exception {
        new SqliteOnvifSchemaMigrator(db.getDataSource()).run(null);
        var transactions = new DataSourceTransactionManager(db.getDataSource());
        var tx = new TransactionTemplate(transactions);
        var assets = new OnvifDeviceManager(new OnvifDeviceStore(db), mock(DeviceManager.class));
        var rules = new OnvifCredentialManager(new OnvifCredentialStore(db), transactions);
        ReflectionTestUtils.setField(assets, "eventRegistrations", registry);
        ReflectionTestUtils.setField(rules, "eventRegistrations", registry);
        var endpoint = "http://192.0.2.1/onvif/device_service";
        var camera = tx.execute(s -> assets.save(null, "camera", "a", endpoint));
        String key = "onvif-" + camera.id();
        var rule = new OnvifCredentialManager.Rule("rule", "rule", "a", "192.0.2.0/24", "fixture");
        rules.replaceTrust(new OnvifCredentialManager.Trust(camera.id(), "a", endpoint, "fixture", "one"));
        rules.save(new OnvifCredentialManager.SealedRule(rule, "sealed-one", "sealed-two"), true);
        var previous = registry.resolveCurrentEventSource("ONVIF", key, null).orElseThrow();
        configure(new Target(camera.id(), previous.registrationId(), previous.authVersion(), rule("on1-seq"), null, List.of()));
        start();
        web();
        var old = permit;
        var first = send(change("1", "true", "A"));
        assertEquals(Status.ACCEPTED, first.status(), first.reason());
        tx.executeWithoutResult(s -> assets.save(camera.id(), "renamed", "a", endpoint));
        assertTrue(ownership.current(old));
        assertTrue(registry.currentSubscription(first.sourceId()).isPresent());
        assertEquals(Status.DUPLICATE, send(change("1", "true", "A")).status());
        switch (changeKind) {
            case "endpoint" -> tx.executeWithoutResult(s -> assets.save(camera.id(), "renamed", "a",
                "http://192.0.2.2/onvif/device_service"));
            case "node" -> tx.executeWithoutResult(s -> assets.save(camera.id(), "renamed", "b", endpoint));
            case "trust" -> rules.replaceTrust(new OnvifCredentialManager.Trust(camera.id(), "a", endpoint, "fixture", "two"));
            case "credential" -> rules.save(new OnvifCredentialManager.SealedRule(rule, "sealed-one", "sealed-three"), false);
            default -> fail();
        }
        var current = registry.resolveCurrentEventSource("ONVIF", key, null).orElseThrow();
        assertNotEquals(previous.registrationId(), current.registrationId());
        assertTrue(registry.currentSubscription(first.sourceId()).isEmpty());
        assertFalse(ownership.current(old));
        assertFalse(ownership.renew(old, java.time.Duration.ofSeconds(60)).isPresent());
        assertEquals(Status.REJECTED, send(change("2", "0", "A")).status());
        assertEquals(1, count("tb_event_signal"));
        assertEquals(1, published.size());
        stop();
        assertEquals("UNKNOWN", events.findEventById(first.eventId()).orElseThrow().status());
        configure(new Target(camera.id(), current.registrationId(), current.authVersion(), rule("on1-seq"), null, List.of()));
        start();
        var second = send(change("1", "true", "A"));
        assertEquals(Status.ACCEPTED, second.status(), second.reason());
        assertNotEquals(first.sourceId(), second.sourceId());
        assertNotEquals(first.eventId(), second.eventId());
        assertEquals(Status.REJECTED, send(old, change("2", "0", "A")).status());
        assertEquals(2, count("tb_event_signal"));
        var grant = acl.grant(PrincipalType.USER, 107L, device.siteId(), ScopeType.DEVICE, current.registrationId(),
            null, Effect.ALLOW);
        assertSameRevision(second.eventId(), "1", "ACTIVE", null);
        read(first.eventId(), 404);
        assertTrue(acl.revoke(grant));
        acl.grant(PrincipalType.USER, 107L, device.siteId(), ScopeType.DEVICE, previous.registrationId(), null, Effect.ALLOW);
        assertSameRevision(first.eventId(), "2", "UNKNOWN", null);
        read(second.eventId(), 404);
        assertEquals(3, published.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"trust", "credential", "rule-recreate", "rule-precedence", "endpoint", "node", "delete"})
    void missingSiteNeverLetsTheOldApprovalResumeAfterAnIdentityChange(String changeKind) throws Exception {
        var fixture = new CameraFixture();
        var old = registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).orElseThrow();
        configure(new Target(fixture.camera.id(), old.registrationId(), old.authVersion(), rule("on1-seq"), null, List.of()));
        start();
        web();
        var grant = acl.grant(PrincipalType.USER, 107L, old.siteId(), ScopeType.DEVICE, old.registrationId(), null, Effect.ALLOW);
        var first = send(change("1", "true", "A"));
        assertEquals(Status.ACCEPTED, first.status(), first.reason());
        assertSameRevision(first.eventId(), "1", "ACTIVE", null);
        int generations = count("tb_device_registration_identity");
        var site = (EventPlatformProperties) ReflectionTestUtils.getField(registry, "properties");
        site.setSiteId(switch (changeKind) {
            case "node", "rule-recreate" -> "wrong-site";
            case "endpoint", "rule-precedence" -> "invalid site";
            default -> null;
        });
        assertFalse(gate.isFormalOnvifV1Enabled());
        fixture.change(changeKind);
        assertEquals(generations, count("tb_device_registration_identity"));
        assertEquals(1, count("tb_event_resource_acl"));
        assertEquals(1, count("tb_event_signal"));
        site.setSiteId(old.siteId());
        assertFalse(gate.isFormalOnvifV1Enabled(), "restoring the deployment site must not reactivate the approved generation");
        assertFalse(ownership.current(permit));
        assertTrue(registry.currentSubscription(first.sourceId()).isEmpty());
        assertTrue(registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).isEmpty());
        assertEquals(Status.REJECTED, send(change("2", "0", "A")).status());
        assertSameRevision(first.eventId(), "1", "ACTIVE", null);
        assertEquals(1, count("tb_event_signal"));
        stop();
        assertSameRevision(first.eventId(), "2", "UNKNOWN", null);
        if ("delete".equals(changeKind)) {
            assertNull(fixture.assets.get(fixture.camera.id()));
            return;
        }
        var camera = new OnvifRegistry(fixture.assets).get(fixture.camera.id());
        if ("node".equals(changeKind)) {
            fixture.book.save(null, new OnvifCredentialBook.RuleInput(
                "new node", camera.node(), fixture.input.cidr(), "fixture", fixture.input.username(), fixture.input.password()));
        }
        if (fixture.book.trust(camera) == null) {
            fixture.book.trust(camera, new OnvifSoap.Information("Fixture", "", "", "one", List.of()));
        }
        assertTrue(fixture.book.match(fixture.book.trust(camera), URI.create(camera.address())).isPresent());
        fixture.tx.executeWithoutResult(tx -> fixture.assets.save(camera.id(), camera.name(), camera.node(), camera.address()));
        var next = registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).orElseThrow();
        assertNotEquals(old.registrationId(), next.registrationId());
        assertFalse(gate.isFormalOnvifV1Enabled());
        configure(new Target(camera.id(), next.registrationId(), next.authVersion(), rule("on1-seq"), null, List.of()));
        start();
        var second = send(change("1", "true", "A"));
        assertEquals(Status.ACCEPTED, second.status(), second.reason());
        assertNotEquals(first.sourceId(), second.sourceId());
        read(second.eventId(), 404);
        assertSameRevision(first.eventId(), "2", "UNKNOWN", null);
        assertTrue(acl.revoke(grant));
        acl.grant(PrincipalType.USER, 107L, old.siteId(), ScopeType.DEVICE, next.registrationId(), null, Effect.ALLOW);
        read(first.eventId(), 404);
        assertSameRevision(second.eventId(), "1", "ACTIVE", null);
    }

    @Test
    void sameTrustAndCredentialsRenamesAndAnUnselectedRulePreserveTheApproval() {
        var fixture = new CameraFixture();
        var original = registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).orElseThrow();
        var site = (EventPlatformProperties) ReflectionTestUtils.getField(registry, "properties");
        for (String deployment : new String[] {null, original.siteId()}) {
            site.setSiteId(deployment);
            fixture.tx.executeWithoutResult(tx ->
                fixture.assets.save(fixture.camera.id(), "edited", "a", fixture.camera.address()));
            fixture.confirm("one");
            fixture.book.save(fixture.rule.id(), new OnvifCredentialBook.RuleInput(
                "renamed", "a", "192.0.2.0/24", "fixture", null, null));
            fixture.book.save(fixture.rule.id(), fixture.input);
            var unused = fixture.book.save(null, new OnvifCredentialBook.RuleInput(
                "unused", "a", "192.0.2.0/24", "", UUID.randomUUID().toString(), UUID.randomUUID().toString()));
            fixture.book.delete(unused.id());
            site.setSiteId(original.siteId());
            assertEquals(original, registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).orElseThrow());
        }
    }

    @Test
    void failedRevocationCannotCommitNewTrustOrLeaveAChildPartiallyRevoked() {
        var fixture = new CameraFixture();
        var original = registry.syncChannelRegistration("ONVIF", fixture.assetId(), "c", "camera");
        var site = (EventPlatformProperties) ReflectionTestUtils.getField(registry, "properties");
        site.setSiteId(null);
        db.execute("""
            CREATE TRIGGER refuse_child BEFORE UPDATE ON tb_channel_registration_identity
            BEGIN SELECT RAISE(ABORT,'synthetic failure'); END
            """);
        assertThrows(DataAccessException.class, () -> fixture.confirm("two"));
        assertEquals("one", fixture.book.trust(fixture.camera).serial());
        site.setSiteId(original.siteId());
        assertEquals(original, registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), "c").orElseThrow());
    }

    @Test
    void ruleChangesAffectOnlyCamerasThatUseTheRuleOnTheSameNode() {
        var fixture = new CameraFixture();
        var other = fixture.tx.execute(tx -> new OnvifRegistry(fixture.assets).save(
            null, "other", "a", "http://192.0.2.2/onvif/device_service"));
        fixture.book.trust(other, new OnvifSoap.Information("Other", "", "", "other", List.of()));
        var fallback = fixture.book.save(null, new OnvifCredentialBook.RuleInput(
            "fallback", "a", "192.0.2.0/24", "", fixture.input.username(), fixture.input.password()));
        assertEquals(fallback.id(), fixture.book.match(fixture.book.trust(other), URI.create(other.address())).orElseThrow().id());
        String otherId = "onvif-" + other.id();
        var original = registry.resolveCurrentEventSource("ONVIF", otherId, null).orElseThrow();
        var site = (EventPlatformProperties) ReflectionTestUtils.getField(registry, "properties");
        site.setSiteId(null);
        fixture.change("credential");
        site.setSiteId(original.siteId());
        assertTrue(registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).isEmpty());
        assertEquals(original, registry.resolveCurrentEventSource("ONVIF", otherId, null).orElseThrow());
    }

    @Test
    void credentialEditsMustNotRevokeANewEndpointBasedOnThePreviousTrustRecord() {
        var fixture = new CameraFixture();
        fixture.tx.executeWithoutResult(tx -> fixture.assets.save(fixture.camera.id(), "moved", "b", fixture.camera.address()));
        var moved = registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).orElseThrow();
        assertEquals("a", fixture.book.trust(fixture.camera).node());
        var site = (EventPlatformProperties) ReflectionTestUtils.getField(registry, "properties");
        site.setSiteId(null);
        fixture.change("credential");
        site.setSiteId(moved.siteId());
        assertEquals(moved, registry.resolveCurrentEventSource("ONVIF", fixture.assetId(), null).orElseThrow());
    }

    private final class CameraFixture {
        final OnvifDeviceManager assets;
        final OnvifCredentialBook book;
        final OnvifCredentialBook.RuleView rule;
        final OnvifCredentialBook.RuleInput input = new OnvifCredentialBook.RuleInput(
            "fixture", "a", "192.0.2.0/24", "fixture", UUID.randomUUID().toString(), UUID.randomUUID().toString());
        final OnvifRegistry.Camera camera;
        final OnvifCredentialDiscovery controller;
        final TransactionTemplate tx;
        final OnvifSoap soap = mock(OnvifSoap.class);

        CameraFixture() {
            new SqliteOnvifSchemaMigrator(db.getDataSource()).run(null);
            var transactions = new DataSourceTransactionManager(db.getDataSource());
            tx = new TransactionTemplate(transactions);
            assets = new OnvifDeviceManager(new OnvifDeviceStore(db), mock(DeviceManager.class));
            var credentials = new OnvifCredentialManager(new OnvifCredentialStore(db), transactions);
            ReflectionTestUtils.setField(assets, "eventRegistrations", registry);
            ReflectionTestUtils.setField(credentials, "eventRegistrations", registry);
            var cameras = new OnvifRegistry(assets);
            camera = tx.execute(s -> cameras.save(null, "camera", "a", "http://192.0.2.1/onvif/device_service"));
            var network = new OnvifNetwork("192.0.2.0/24");
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            book = new OnvifCredentialBook(credentials, network, Base64.getEncoder().encodeToString(key));
            rule = book.save(null, input);
            var media = mock(OnvifMedia.class);
            controller = new OnvifCredentialDiscovery(book, media, network, cameras, mock(OnvifEnrollment.class), soap);
            when(media.discover("a")).thenReturn(List.of(new OnvifMedia.Discovery("camera", camera.address(), "fixture")));
            assertEquals("pending", controller.scan("1", "a").getData().get(0).state());
            confirm("one");
        }

        String assetId() {
            return "onvif-" + camera.id();
        }

        void confirm(String serial) {
            var info = new OnvifSoap.Information("Fixture", "", "", serial, List.of());
            when(soap.inspect(eq(URI.create(camera.address())), any())).thenReturn(info);
            var approval = new OnvifCredentialDiscovery.Approval("a", camera.address(), "camera", "fixture", rule.id());
            var confirmed = tx.execute(s -> controller.confirm("1", approval).getData());
            assertEquals(camera.id(), confirmed.camera().id());
            assertEquals(serial, book.trust(camera).serial());
        }

        void change(String changeKind) {
            switch (changeKind) {
                case "trust" -> confirm("two");
                case "credential" -> book.save(rule.id(), new OnvifCredentialBook.RuleInput(
                    "fixture", "a", input.cidr(), "fixture", null, UUID.randomUUID().toString()));
                case "rule-recreate" -> {
                    book.delete(rule.id());
                    assertNotEquals(rule.id(), book.save(null, input).id());
                }
                case "rule-precedence" -> book.save(null, new OnvifCredentialBook.RuleInput(
                    "preferred", "a", "192.0.2.1/32", "fixture", input.username(), input.password()));
                case "endpoint" -> tx.executeWithoutResult(s -> assets.save(camera.id(), "camera", "a",
                    "http://192.0.2.2/onvif/device_service"));
                case "node" -> tx.executeWithoutResult(s -> assets.save(camera.id(), "camera", "b", camera.address()));
                case "delete" -> tx.executeWithoutResult(s -> assets.delete(camera.id()));
                default -> fail(changeKind);
            }
        }
    }

    @Test
    void sameAssetAcrossProtocolsStaysSeparateEvenWhenReplayingAfterAProcessRestart() {
        start();
        var onvif = send(change("1", "1", "A"));
        var owner = registry.syncDeviceRegistration("GB28181", device.deviceId(), "sip", ZoneOffset.UTC);
        var trigger = DeviceSignal.builder().siteId(owner.siteId()).protocol(DeviceEventProtocolEnum.GB28181)
            .deviceId(owner.deviceId()).registrationId(owner.registrationId()).authVersion(owner.authVersion())
            .deviceName("camera").eventType("motion.detected")
            .originalType("GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2")
            .signalType(DeviceSignalTypeEnum.TRIGGER).dedupStrategy(DeviceEventDedupStrategyEnum.GB1)
            .topicNamespaceUri("Notify.Alarm").topicLocalPath("").gbPacketDeviceId(owner.deviceId())
            .gbSn("1").gbAlarmMethod("5").gbAlarmType("2").rawOccurredAt(time.formatUtc30(START.plusSeconds(1)))
            .receivedAt(time.formatUtc30(START)).captureEpoch(1L).build();
        var instant = writer.ingest(trigger);
        assertEquals(Status.ACCEPTED, instant.status(), instant.reason());
        assertNotEquals(onvif.sourceId(), instant.sourceId());
        assertNotEquals(onvif.eventId(), instant.eventId());
        assertEquals(2, count("tb_event_source_state"));
        assertEquals(2, count("tb_event"));
        assertEquals(2, count("tb_event_signal"));
        assertEquals(2, published.size());
        connect();
        var replay = writer.ingest(trigger);
        assertEquals(Status.DUPLICATE, replay.status());
        assertEquals(instant.eventId(), replay.eventId());
        assertEquals(1L, replay.eventRevision());
        assertEquals(2, published.size());
        assertEquals("ACTIVE", events.findEventById(onvif.eventId()).orElseThrow().status());
        assertEquals(2, count("tb_event_signal"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void acknowledgementAndRecoveryCommuteWithoutCrossWriting(boolean acknowledgeFirst) throws Exception {
        var legacy = new LegacyAlarmFixture(db.getDataSource());
        var asset = "onvif-one";
        var endpoint = "http://192.0.2.1/onvif/device_service";
        var registration = new OnvifDeviceManager.Registration("one", "camera", "node-a", endpoint);
        var camera = new OnvifRegistry.Camera("one", "camera", "node-a", endpoint);
        var row = new OnvifDeviceStore.RegistrationRow("one", "camera", "node-a", endpoint);
        var store = mock(OnvifDeviceStore.class);
        var cameras = mock(OnvifDeviceManager.class);
        when(store.lockAlarmSource("one", asset)).thenReturn(new OnvifDeviceStore.AlarmSource(
            row, asset, DeviceAgreementEnum.ONVIF_IPC.getType(), "node-a", "192.0.2.1", 80));
        when(cameras.getCascadeRegistration(asset, asset)).thenReturn(registration);
        List<Object> notifications = new ArrayList<>();
        var alarms = new OnvifAlarmManager(store, cameras, legacy.manager(), notifications::add);
        var old = new OnvifAlarmNotifications(alarms);
        var motion = new Notification("tns1:" + CELL, START.plusSeconds(1).toString(), Map.of("IsMotion", "true"));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        tx.executeWithoutResult(ignored -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(old.accept(camera, List.of(), List.of(motion), 20).isEmpty());
            assertTrue(notifications.isEmpty());
        });
        assertEquals(1, notifications.size());
        assertInstanceOf(SseRelayEvent.class, notifications.get(0));
        assertEquals(0, count("tb_event_signal"));
        assertEquals(0, count("tb_event_source_state"));
        assertEquals(0, count("tb_event"));
        start();
        var event = send(change("1", "true", "A"));
        assertEquals("ACTIVE", event.eventStatus());
        var page = legacy.list(asset);
        assertEquals(1L, page.getLong("total"));
        var entry = page.getJSONArray("items").getJSONObject(0);
        long alarmId = entry.getLongValue("id");
        assertEquals(0, entry.getIntValue("ackStatus"));
        var active = events.findEventById(event.eventId()).orElseThrow();
        if (acknowledgeFirst) legacy.acknowledge(alarmId);
        assertEquals(active, events.findEventById(event.eventId()).orElseThrow());
        assertEquals(1, published.size());
        var beforeEnd = legacy.list(asset);
        assertEquals("ENDED", send(change("2", "false", "A")).eventStatus());
        assertEquals(beforeEnd, legacy.list(asset));
        var ended = events.findEventById(event.eventId()).orElseThrow();
        if (!acknowledgeFirst) legacy.acknowledge(alarmId);
        tx.executeWithoutResult(ignored -> assertTrue(old.accept(camera, List.of(), List.of(motion), 20).isEmpty()));
        var finalPage = legacy.list(asset);
        assertEquals(1L, finalPage.getLong("total"));
        assertEquals(1, finalPage.getJSONArray("items").getJSONObject(0).getInteger("ackStatus"));
        assertEquals(ended, events.findEventById(event.eventId()).orElseThrow());
        assertEquals(1, notifications.size());
        assertEquals(2, published.size());
        assertEquals(2, count("tb_event_signal"));
    }
}
