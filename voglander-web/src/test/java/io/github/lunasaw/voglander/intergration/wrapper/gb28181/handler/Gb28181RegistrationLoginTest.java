package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.aopalliance.intercept.MethodInterceptor;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.luna.common.dto.ResultDTOUtils;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gb28181.common.entity.response.DeviceInfo;
import io.github.lunasaw.gbproxy.server.api.ingress.GbAlarmReceipt;
import io.github.lunasaw.gbproxy.server.api.ingress.GbRegistrationSession;
import io.github.lunasaw.gbproxy.server.transmit.request.register.RegisterInfo;
import io.github.lunasaw.sipgateway.core.config.GatewayProperties;
import io.github.lunasaw.sipgateway.gb28181.forwarder.Gb28181EventForwarder;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.client.service.device.DeviceCommandService;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.Decision;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ResourceTarget;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.SessionPrincipal;
import io.github.lunasaw.voglander.common.event.AlarmCreatedEvent;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier.VoglanderBusinessNotifierFallback;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.AlarmDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine;
import io.github.lunasaw.voglander.manager.event.EventAssetIdentity;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventRegistrationChanged;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.event.EventRegistrationSnapshot;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;
import io.github.lunasaw.voglander.manager.event.InboundEventDispatcher;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.routing.DeviceNodeRouteService;
import io.github.lunasaw.voglander.manager.routing.NodeAliveService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.manager.service.impl.DeviceChannelServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.DeviceServiceImpl;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.repository.mapper.DeviceChannelMapper;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;
import io.github.lunasaw.voglander.service.command.DeviceAgreementService;
import io.github.lunasaw.voglander.service.login.DeviceRegisterServiceImpl;
import io.github.lunasaw.voglander.service.subscription.DeviceSubscriptionService;
import jakarta.xml.bind.JAXBContext;

/** E12/E27. REGISTER crosses the real login and asset transaction before any binding or alarm. */
class Gb28181RegistrationLoginTest {
    private static final String DEVICE = "34020000001110000001";
    private static final String CHANNEL = "34020000001320000009";
    private static final String SITE = "site-login";
    private static final String PEER = "192.0.2.2";
    private static final String OTHER = "192.0.2.3";
    private static final String PROTOCOL = "GB28181";
    private static final String PERMISSION = "Device:Device:Query";
    private static final Instant RECEIVED = Instant.parse("2026-12-26T09:00:04.123456789Z");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final SessionPrincipal USER = new SessionPrincipal(17, "sid", RECEIVED.plusSeconds(300));

    private final List<Object> published = new ArrayList<>();
    private final DeviceCommandService commands = mock(DeviceCommandService.class);
    private final DeviceNodeRouteService routes = mock(DeviceNodeRouteService.class);
    private final DeviceSubscriptionService subscriptions = mock(DeviceSubscriptionService.class);
    private final AlarmManager alarms = mock(AlarmManager.class);
    private JdbcTemplate db;
    private DeviceManager devices;
    private EventRegistrationIdentityManager identities;
    private EventResourceAclManager acl;
    private DeviceEventManager events;
    private Gb28181EventForwarder gateway;
    private Runnable afterWrite;

    @BeforeEach
    void setup(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("login.db"));
        var init = new SqliteSchemaInitializer();
        setField(init, "dataSource", source);
        init.initSchemaIfEmpty();
        db = new JdbcTemplate(source);
        var config = new MybatisConfiguration(new Environment("login", new SpringManagedTransactionFactory(), source));
        config.addMapper(DeviceMapper.class);
        config.addMapper(DeviceChannelMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        var rows = new DeviceServiceImpl();
        setField(rows, "baseMapper", session.getMapper(DeviceMapper.class));
        var channelRows = new DeviceChannelServiceImpl();
        setField(channelRows, "baseMapper", session.getMapper(DeviceChannelMapper.class));
        var channels = new DeviceChannelManager();
        setField(channels, "deviceChannelService", channelRows);

        // The asset, zone and channel were confirmed before either TCP registration.
        identities = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db),
            new EventPlatformProperties(SITE), Clock.fixed(RECEIVED.minusSeconds(120), ZoneOffset.UTC));
        var bindings = new GbRegistrationBindings(identities);
        identities.setApplicationEventPublisher(change -> bindings.changed((EventRegistrationChanged) change));
        var manager = new DeviceManager();
        setField(manager, "deviceService", rows);
        setField(manager, "deviceAssembler", new DeviceAssembler());
        setField(manager, "cacheManager", new NoOpCacheManager());
        setField(manager, "eventRegistrations", identities);
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(new DataSourceTransactionManager(source));
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(manager);
        proxy.addAdvice(advice);
        proxy.addAdvice((MethodInterceptor) invocation -> {
            Object result = invocation.proceed();
            if (afterWrite != null && TransactionSynchronizationManager.isActualTransactionActive()) {
                Runnable probe = afterWrite;
                afterWrite = null;
                probe.run();
            }
            return result;
        });
        devices = (DeviceManager) proxy.getProxy();

        var node = mock(NodeAliveService.class);
        when(node.getLocalNodeId()).thenReturn("node-1");
        when(commands.supportProtocols()).thenReturn(Set.of(1));
        when(commands.queryDevice(any())).thenReturn(ResultDTOUtils.success());
        when(commands.queryChannel(any())).thenReturn(ResultDTOUtils.success());
        var login = new DeviceRegisterServiceImpl();
        setField(login, "deviceManager", devices);
        setField(login, "deviceChannelManager", channels);
        setField(login, "deviceAgreementService", new DeviceAgreementService(List.of(commands)));
        setField(login, "deviceNodeRouteService", routes);
        setField(login, "nodeAliveService", node);
        setField(login, "deviceSubscriptionService", subscriptions);

        Clock now = Clock.fixed(RECEIVED.plusSeconds(3), ZoneOffset.UTC);
        var users = mock(UserService.class);
        var roles = mock(UserManager.class);
        var enabled = new UserDTO();
        enabled.setId(USER.userId());
        enabled.setStatus(1);
        when(users.getUserBySession(USER.userId(), USER.sessionId())).thenReturn(enabled);
        when(roles.hasActiveRolePermission(USER.userId(), PERMISSION)).thenReturn(true);
        acl = new EventResourceAclManager(new EventResourceAclStore(db), users, roles, now);
        setField(acl, "registrations", identities);
        var codec = new DeviceEventCanonicalCodec();
        var validator = new DeviceEventClockValidator();
        var diagnostics = new DeviceEventDiagnostics();
        events = new DeviceEventManager(new DeviceEventStore(db), identities, new DeviceEventStateMachine(codec),
            codec, validator, diagnostics, published::add, now, 3, 0L, millis -> {});
        var handler = new Gb28181ProtocolHandler();
        when(alarms.add(any(AlarmDTO.class))).thenReturn(91L);
        setField(handler, "alarmManager", alarms);
        setField(handler, "subscriptionManager", mock(DeviceSubscriptionManager.class));
        setField(handler, "deviceRegisterService", login);
        setField(handler, "registrationBindings", bindings);
        setField(handler, "eventPublisher", (org.springframework.context.ApplicationEventPublisher) published::add);
        setField(handler, "deviceSignalIngestPort", events);
        setField(handler, "motionSignalNormalizer",
            new Gb28181MotionSignalNormalizer(identities, devices, channels, validator, diagnostics, now));
        var notifier = new VoglanderBusinessNotifierFallback();
        setField(notifier, "dispatcher", new InboundEventDispatcher(List.of(handler)));
        gateway = new Gb28181EventForwarder(notifier, null, new GatewayProperties(), null);
    }

    private EventRegistrationSnapshot provision(int type) {
        var device = new DeviceDTO();
        device.setType(type);
        device.setDeviceId(DEVICE);
        device.setIp(PEER);
        device.setPort(5060);
        device.setServerIp("192.0.2.1");
        device.setStatus(0);
        var info = new DeviceDTO.ExtendInfo();
        info.setSerialNumber("original");
        info.setStreamMode("TCP-PASSIVE");
        device.setExtendInfo(info);
        assertNotNull(devices.add(device));
        identities.freezeDeviceTimeZone(snapshot().device().registrationId(), ZONE);
        db.update("INSERT INTO tb_device_channel (device_id, channel_id) VALUES (?, ?)", DEVICE, CHANNEL);
        var channel = identities.syncChannelRegistration(PROTOCOL, DEVICE, CHANNEL,
            EventAssetIdentity.channelFingerprint(DEVICE, CHANNEL));
        acl.grant(PrincipalType.USER, USER.userId(), SITE, ScopeType.CHANNEL,
            channel.registrationId(), channel.channelRegistrationId(), Effect.ALLOW);
        return snapshot();
    }

    private EventRegistrationSnapshot snapshot() {
        return identities.currentSnapshot(PROTOCOL, DEVICE).orElseThrow();
    }

    private static RegisterInfo register(String peer) {
        var info = new RegisterInfo();
        info.setExpire(3600);
        info.setTransport("TCP");
        info.setLocalIp("192.0.2.1");
        info.setRemoteIp(peer);
        info.setRemotePort(5060);
        info.setRegisterTime(Date.from(RECEIVED.minusSeconds(4)));
        return info;
    }

    private Session currentLogin() {
        var session = new Session(DEVICE, RECEIVED.minusSeconds(4));
        gateway.onDeviceRegister(DEVICE, register(PEER), session);
        assertNotNull(session.lookup);
        return session;
    }

    private void assertLoginEffects(int count) {
        verify(commands, times(count)).queryDevice(any());
        verify(commands, times(count)).queryChannel(any());
        verify(routes, times(count)).registerDevice(DEVICE, "node-1");
        verify(subscriptions, times(count)).resubscribeOnRegister(DEVICE);
        assertEquals(count, published.stream().filter(
            event -> event instanceof SseRelayEvent relay && "device.register".equals(relay.getTopic())).count());
    }

    private void assertOwnerUnchanged(EventRegistrationSnapshot original, Session current) {
        assertEquals(PEER, devices.getByDeviceId(DEVICE).getIp());
        assertEquals(original, snapshot());
        assertTrue(current.isCurrent());
        assertNotNull(current.lookup.apply(CHANNEL));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_device_registration_identity", Integer.class));
        var channel = original.channels().get(0);
        assertEquals(ZONE, channel.deviceTimeZone());
        assertEquals(Decision.ALLOW, acl.authorize(USER, PERMISSION,
            new ResourceTarget(SITE, channel.registrationId(), channel.channelRegistrationId())));
        assertEquals(Decision.DENY, acl.authorize(USER, PERMISSION,
            new ResourceTarget(SITE, channel.registrationId(), null)));
        assertLoginEffects(1);
    }

    @Test
    void sameNvrLoginKeepsFrozenOwnerAndPermittedAlarm() throws Exception {
        var original = provision(2);
        var current = currentLogin();
        var saved = devices.getByDeviceId(DEVICE);
        assertEquals(2, saved.getType());
        assertEquals(1, saved.getStatus());
        assertEquals("original", saved.getExtendInfo().getSerialNumber());
        assertEquals("TCP-PASSIVE", saved.getExtendInfo().getStreamMode());
        assertEquals("TCP", saved.getExtendInfo().getTransport());
        assertEquals(3600, saved.getExtendInfo().getExpires());
        assertOwnerUnchanged(original, current);

        var input = new ClassPathResource("protocol/device-event/v1/gb28181/alarm.xml");
        DeviceAlarmNotify alarm;
        try (var stream = input.getInputStream()) {
            alarm = (DeviceAlarmNotify) JAXBContext.newInstance(DeviceAlarmNotify.class).createUnmarshaller().unmarshal(stream);
        }
        var receipt = new GbAlarmReceipt(RECEIVED, current, alarm.getDeviceId(), alarm.getSn(),
            String.valueOf(alarm.getAlarmMethod()), String.valueOf(alarm.getInfo().getAlarmType()),
            String.valueOf(alarm.getAlarmTime()), String.valueOf(alarm.getAlarmPriority()), current.lookup.apply(CHANNEL));
        gateway.onAlarmNotify(CHANNEL, alarm, receipt);
        var visible = events.queryAuthorizedPage(
            new DeviceEventQueryDTO(SITE, null, null, null, null, null, null, null, null, 1, 20),
            acl.resolveQueryScope(USER, PERMISSION, SITE));
        assertEquals(1L, visible.total());
        var item = visible.items().get(0);
        assertEquals(DEVICE, item.deviceId());
        assertEquals(CHANNEL, item.channelId());
        assertEquals(RECEIVED.toEpochMilli(), item.receivedTime());
        assertEquals(RECEIVED.minusSeconds(3).toEpochMilli(), item.occurredTime());
        assertEquals(RECEIVED.toString(), new DeviceEventStore(db).findEventById(item.eventId()).orElseThrow().receivedAt());
        verify(alarms).add(any(AlarmDTO.class));
        assertEquals(1, published.stream().filter(AlarmCreatedEvent.class::isInstance).count());
        assertEquals(1, published.stream().filter(DeviceEventCommittedAppEvent.class::isInstance).count());
    }

    @Test
    void staleVerifiedCallbackCannotOverwriteNewerLogin() {
        // A camera with a catalog avoids coupling this failure to the NVR default-type regression.
        var original = provision(1);
        var delayed = new Session(DEVICE, RECEIVED.minusSeconds(6));
        delayed.invalidate();
        var current = currentLogin();
        gateway.onDeviceRegister(DEVICE, register(OTHER), delayed);
        assertOwnerUnchanged(original, current);
        assertNull(delayed.lookup);
    }

    @Test
    void sessionLostBeforeCommitRollsBackEndpointAndRetirement() {
        var original = provision(1);
        var current = currentLogin();
        var delayed = new Session(DEVICE, RECEIVED.minusSeconds(6));
        afterWrite = () -> {
            assertEquals(OTHER, db.queryForObject("SELECT ip FROM tb_device WHERE device_id=?", String.class, DEVICE));
            assertNotEquals(original.device().registrationId(), snapshot().device().registrationId());
            assertTrue(snapshot().channels().isEmpty());
            assertTrue(current.isCurrent());
            delayed.invalidate();
        };
        gateway.onDeviceRegister(DEVICE, register(OTHER), delayed);
        assertNull(afterWrite, "must reach the transaction between SQL and commit");
        assertFalse(delayed.isCurrent());
        assertOwnerUnchanged(original, current);
    }

    @Test
    void invalidatedFirstLoginRollsBackNewAsset() {
        var revoked = new Session(DEVICE, RECEIVED.minusSeconds(6));
        afterWrite = () -> {
            assertEquals(DEVICE, snapshot().device().deviceId());
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_device", Integer.class));
            revoked.invalidate();
        };
        gateway.onDeviceRegister(DEVICE, register(PEER), revoked);
        assertNull(afterWrite);
        assertFalse(revoked.isCurrent());
        assertNull(devices.getByDeviceId(DEVICE));
        assertTrue(identities.currentSnapshot(PROTOCOL, DEVICE).isEmpty());
        assertLoginEffects(0);
    }

    @Test
    void mismatchedSenderCannotRegisterAnotherAsset() {
        var original = provision(1);
        var current = currentLogin();
        var other = new Session("34020000001110000002", RECEIVED.minusSeconds(2));
        gateway.onDeviceRegister(DEVICE, register(OTHER), other);
        assertNull(other.lookup);
        assertOwnerUnchanged(original, current);
    }

    @Test
    void deviceInfoFillsBlankNameButPreservesOperatorEdits() {
        gateway.onDeviceRegister(DEVICE, register(PEER));
        DeviceInfo report = new DeviceInfo();
        report.setResult("OK");
        report.setDeviceName("  Gate camera  ");
        gateway.onDeviceInfoResponse(DEVICE, "101", report);
        var first = devices.getByDeviceId(DEVICE);
        assertEquals("Gate camera", first.getName());
        assertNotNull(first.getExtendInfo().getDeviceInfo());

        var edit = new DeviceDTO();
        edit.setName("Local alias");
        devices.updateById(first.getId(), edit);
        gateway.onDeviceRegister(DEVICE, register(PEER));
        report.setDeviceName("Updated camera");
        gateway.onDeviceInfoResponse(DEVICE, "102", report);
        var updated = devices.getByDeviceId(DEVICE);
        assertEquals("Local alias", updated.getName());
        assertTrue(updated.getExtendInfo().getDeviceInfo().contains("Updated camera"));
    }

    @Test
    void ignoresMissingOrRejectedReportedName() {
        gateway.onDeviceRegister(DEVICE, register(PEER));
        String original = devices.getByDeviceId(DEVICE).getName();
        DeviceInfo report = new DeviceInfo();
        report.setResult("ERROR");
        report.setDeviceName("Not accepted");
        gateway.onDeviceInfoResponse(DEVICE, "103", report);
        assertEquals(original, devices.getByDeviceId(DEVICE).getName());
        report.setResult("OK");
        report.setDeviceName("  ");
        gateway.onDeviceInfoResponse(DEVICE, "104", report);
        assertEquals(original, devices.getByDeviceId(DEVICE).getName());
    }

    @Test
    void legacyLoginCreatesIpcAndReusesKnownNvr() {
        gateway.onDeviceRegister(DEVICE, register(PEER));
        assertEquals(1, devices.getByDeviceId(DEVICE).getType());
        var edit = new DeviceDTO();
        edit.setType(2);
        devices.updateById(devices.getByDeviceId(DEVICE).getId(), edit);
        var nvr = snapshot();
        gateway.onDeviceRegister(DEVICE, register(PEER));
        assertEquals(2, devices.getByDeviceId(DEVICE).getType());
        assertEquals(nvr, snapshot());
        assertLoginEffects(2);
    }

    @Test
    void explicitTypeEditStillRetiresOwnerAndChannel() {
        var original = provision(2);
        var current = currentLogin();
        var edit = new DeviceDTO();
        edit.setDeviceId(DEVICE);
        edit.setType(1);
        var before = snapshot();
        devices.saveOrUpdate(edit);
        assertEquals(1, devices.getByDeviceId(DEVICE).getType());
        assertNotEquals(before.device().registrationId(), snapshot().device().registrationId());
        assertRetired(original, current);
    }

    @Test
    void validEndpointChangeStillRetiresOwnerAndChannel() {
        var original = provision(2);
        var current = currentLogin();
        gateway.onDeviceRegister(DEVICE, register(OTHER), new Session(DEVICE, RECEIVED.minusSeconds(2)));
        assertEquals(OTHER, devices.getByDeviceId(DEVICE).getIp());
        assertEquals(2, devices.getByDeviceId(DEVICE).getType());
        assertRetired(original, current);
        assertLoginEffects(2);
    }

    private void assertRetired(EventRegistrationSnapshot original, Session previous) {
        assertFalse(previous.isCurrent());
        var replacement = snapshot();
        assertNotEquals(original.device().registrationId(), replacement.device().registrationId());
        assertNull(replacement.device().deviceTimeZone());
        assertTrue(replacement.channels().isEmpty());
        var channel = identities.syncChannelRegistration(PROTOCOL, DEVICE, CHANNEL,
            EventAssetIdentity.channelFingerprint(DEVICE, CHANNEL));
        assertNotEquals(original.channels().get(0).channelRegistrationId(), channel.channelRegistrationId());
        assertEquals(Decision.DENY, acl.authorize(USER, PERMISSION,
            new ResourceTarget(SITE, channel.registrationId(), channel.channelRegistrationId())));
    }

    private static final class Session implements GbRegistrationSession {
        private final String sender;
        private final Instant at;
        private final UUID generation = UUID.randomUUID();
        private boolean current = true;
        private Function<String, ?> lookup;

        Session(String sender, Instant at) {
            this.sender = sender;
            this.at = at;
        }

        @Override public String senderId() { return sender; }
        @Override public UUID generation() { return generation; }
        @Override public Instant receivedAt() { return at; }
        @Override public Instant expiresAt() { return at.plusSeconds(3600); }
        @Override public boolean isCurrent() { return current; }
        @Override public void invalidate() { current = false; }
        @Override public boolean bind(Function<String, ?> snapshot) {
            if (!current || lookup != null) {
                return false;
            }
            lookup = snapshot;
            return true;
        }
    }
}
