package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.StringReader;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gbproxy.server.api.ingress.GbAlarmReceipt;
import io.github.lunasaw.gbproxy.server.api.ingress.GbRegistrationSession;
import io.github.lunasaw.sipgateway.core.config.GatewayProperties;
import io.github.lunasaw.sipgateway.gb28181.forwarder.Gb28181EventForwarder;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.service.device.DeviceRegisterService;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier.VoglanderBusinessNotifier;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier.VoglanderBusinessNotifierFallback;
import io.github.lunasaw.voglander.manager.event.InboundEventDispatcher;
import io.github.lunasaw.voglander.manager.event.ShardDispatcher;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventPageDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.client.service.event.DeviceSignalIngestPort;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDiagnosticCode;
import io.github.lunasaw.voglander.common.event.AlarmCreatedEvent;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.AlarmDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.service.event.OnvifV1IngestionGate;
import jakarta.xml.bind.JAXBContext;

@DisplayName("PR-4 GB28181 V1 集成与 ONVIF 关闭门禁 — Sip-Proxy 1.8.10 / device-simulator 对齐、E03/E15 故障隔离")
class Gb28181MotionSignalIntegrationTest {

    private static final String SITE_ID = "site-shanghai-01";
    private static final String NVR_ID = "34020000001180000001";
    private static final String NVR_ID_2 = "34020000001180000002";
    private static final String CH_GB_ID = "34020000001320000001";
    private static final Instant NOW = Instant.parse("2026-12-25T10:00:05Z");

    @TempDir
    Path tempDir;

    private DriverManagerDataSource dataSource;
    private DeviceEventStore eventStore;
    private EventRegistrationIdentityManager registrationManager;
    private DeviceEventDiagnostics diagnostics;
    private DeviceEventManager eventManager;
    private DeviceManager deviceManager;
    private DeviceChannelManager deviceChannelManager;
    private AlarmManager alarmManager;
    private List<Object> publishedEvents;
    private Gb28181ProtocolHandler handler;
    private Gb28181MotionSignalNormalizer normalizer;
    private GbRegistrationBindings bindings;
    private TestSession verified;

    private static final class TestSession implements GbRegistrationSession {
        private final UUID generation = UUID.randomUUID();
        private final String sender;
        private final Instant registeredAt;
        private boolean valid = true;
        private volatile Function<String, ?> lookup;

        TestSession(String sender, Instant registeredAt) {
            this.sender = sender;
            this.registeredAt = registeredAt;
        }

        @Override public UUID generation() { return generation; }
        @Override public String senderId() { return sender; }
        @Override public Instant receivedAt() { return registeredAt; }
        @Override public Instant expiresAt() { return registeredAt.plusSeconds(3600); }
        @Override public boolean isCurrent() { return valid; }
        @Override public void invalidate() { valid = false; }
        @Override public boolean bind(Function<String, ?> snapshot) {
            if (!valid || lookup != null) {
                return false;
            }
            lookup = snapshot;
            return true;
        }
    }

    private static DeviceEvent register(TestSession session) {
        return new DeviceEvent("gb28181", "Lifecycle", "Register", session.senderId(), null,
            session.receivedAt().toEpochMilli(), Map.of("expire", 3600), "node-1",
            new GbRegistrationBindings.Registration(session));
    }

    private DeviceEvent received(Map<String, Object> payload, Instant receivedAt) {
        String channel = String.valueOf(payload.get("deviceId"));
        Object type = payload.get("info") instanceof Map<?, ?> info ? info.get("alarmType") : null;
        GbAlarmReceipt receipt = new GbAlarmReceipt(receivedAt, verified, channel, text(payload.get("sn")),
            text(payload.get("alarmMethod")), text(type), text(payload.get("alarmTime")),
            text(payload.get("alarmPriority")), verified.lookup.apply(channel));
        return new DeviceEvent("gb28181", "Notify", "Alarm", channel, null, NOW.toEpochMilli(),
            payload, "node-1", new GbRegistrationBindings.Alarm(receipt));
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        dataSource = ds;
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("gb28181-v1.db").toAbsolutePath() + "?busy_timeout=10000");

        SqliteSchemaInitializer init = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(init, "dataSource", ds);
        init.initSchemaIfEmpty();

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        eventStore = new DeviceEventStore(jdbc);
        EventRegistrationIdentityStore regStore = new EventRegistrationIdentityStore(jdbc);
        EventPlatformProperties props = new EventPlatformProperties();
        props.setSiteId(SITE_ID);
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        registrationManager = new EventRegistrationIdentityManager(regStore, props, Clock.fixed(NOW.minusSeconds(60), ZoneOffset.UTC));
        bindings = new GbRegistrationBindings(registrationManager);

        DeviceEventCanonicalCodec codec = new DeviceEventCanonicalCodec();
        DeviceEventClockValidator clockValidator = new DeviceEventClockValidator();
        diagnostics = new DeviceEventDiagnostics();
        DeviceEventStateMachine stateMachine = new DeviceEventStateMachine(codec);

        publishedEvents = new ArrayList<>();
        ApplicationEventPublisher publisher = publishedEvents::add;

        eventManager = new DeviceEventManager(
            eventStore, registrationManager, stateMachine, codec, clockValidator, diagnostics,
            publisher, fixedClock, 3, 0L, millis -> {});

        deviceManager = mock(DeviceManager.class);
        deviceChannelManager = mock(DeviceChannelManager.class);
        alarmManager = mock(AlarmManager.class);
        DeviceSubscriptionManager subscriptionManager = mock(DeviceSubscriptionManager.class);
        when(alarmManager.add(any(AlarmDTO.class))).thenReturn(101L);

        normalizer = new Gb28181MotionSignalNormalizer(
            registrationManager, deviceManager, deviceChannelManager, clockValidator, diagnostics, fixedClock);

        handler = new Gb28181ProtocolHandler();
        ReflectionTestUtils.setField(handler, "alarmManager", alarmManager);
        ReflectionTestUtils.setField(handler, "subscriptionManager", subscriptionManager);
        ReflectionTestUtils.setField(handler, "eventPublisher", publisher);
        ReflectionTestUtils.setField(handler, "motionSignalNormalizer", normalizer);
        ReflectionTestUtils.setField(handler, "deviceSignalIngestPort", eventManager);

        // Register NVR + sub-channel with frozen Asia/Shanghai timezone
        registrationManager.syncDeviceRegistration("GB28181", NVR_ID, "fp-nvr-1", ZoneId.of("Asia/Shanghai"));
        registrationManager.syncChannelRegistration("GB28181", NVR_ID, CH_GB_ID, "fp-ch-1");

        DeviceDTO nvrDto = new DeviceDTO();
        nvrDto.setDeviceId(NVR_ID);
        nvrDto.setName("大门NVR");
        when(deviceManager.getByDeviceId(NVR_ID)).thenReturn(nvrDto);

        DeviceChannelDTO chDto = new DeviceChannelDTO();
        chDto.setDeviceId(NVR_ID);
        chDto.setChannelId(CH_GB_ID);
        chDto.setName("东门枪机");
        when(deviceChannelManager.listByChannelId(CH_GB_ID)).thenReturn(List.of(chDto));
        when(deviceChannelManager.getDtoByDeviceId(NVR_ID, CH_GB_ID)).thenReturn(chDto);
        ReflectionTestUtils.setField(handler, "registrationBindings", bindings);
        verified = new TestSession(NVR_ID, NOW.minusSeconds(5));
        bindings.registered(register(verified));
        assertNotNull(verified.lookup);
        assertNotNull(verified.lookup.apply(CH_GB_ID));
        assertNull(verified.lookup.apply("unknown"));
    }

    @Test
    @DisplayName("device-simulator GbEvents XML 经 Sip-Proxy 1.8.10 JAXB/FastJSON2 入站 -> NVR 子通道消歧、冻结时区转换与 description=null")
    @SuppressWarnings("unchecked")
    void deviceSimulatorXmlThroughSipProxy1810PayloadCreatesMotionEventWithDisambiguation() throws Exception {
        // Exact XML wire format emitted by device-simulator GbEvents.java (lines 221-226)
        String simulatorXml = """
            <?xml version="1.0" encoding="GB2312"?>
            <Notify>
              <CmdType>Alarm</CmdType>
              <SN>00744523</SN>
              <DeviceID>34020000001320000001</DeviceID>
              <AlarmPriority>2</AlarmPriority>
              <AlarmMethod>5</AlarmMethod>
              <AlarmTime>2026-12-25T18:00:00</AlarmTime>
              <AlarmDescription>motion</AlarmDescription>
              <Info>
                <AlarmType>2</AlarmType>
              </Info>
            </Notify>
            """;

        // Parse through real Sip-Proxy 1.8.10 DeviceAlarmNotify JAXB binding + FastJSON2 round-trip (Gb28181EventForwarder)
        JAXBContext jaxb = JAXBContext.newInstance(DeviceAlarmNotify.class);
        DeviceAlarmNotify parsed = (DeviceAlarmNotify) jaxb.createUnmarshaller().unmarshal(new StringReader(simulatorXml));
        Map<String, Object> payload = JSON.parseObject(JSON.toJSONString(parsed), Map.class);

        // Sip-Proxy 1.8.10 AlarmNotifyMessageHandler passes parsed.deviceId (the channel ID!) as DeviceEvent.deviceId
        DeviceEvent inbound = received(payload, NOW);

        handler.handle(inbound);

        // Legacy alarm still runs 100% unchanged
        verify(alarmManager, times(1)).add(any(AlarmDTO.class));
        assertEquals(1, publishedEvents.stream().filter(AlarmCreatedEvent.class::isInstance).count());

        // V1 event committed with disambiguated (NVR_ID, CH_GB_ID), Asia/Shanghai -> UTC, description=null, sourceKey=null
        List<DeviceEventCommittedAppEvent> v1Events = publishedEvents.stream()
            .filter(DeviceEventCommittedAppEvent.class::isInstance)
            .map(DeviceEventCommittedAppEvent.class::cast)
            .toList();
        assertEquals(1, v1Events.size());
        assertEquals(DeviceEventCommittedAppEvent.ChangeType.CREATED, v1Events.get(0).changeType());
        assertEquals(1L, v1Events.get(0).revision());

        DeviceEventPageDTO page = queryAllInSite();
        assertEquals(1L, page.total());
        DeviceEventDTO dto = page.items().get(0);
        assertEquals("motion.detected", dto.eventType());
        assertEquals("移动侦测", dto.eventName());
        assertEquals("INSTANT", dto.eventMode());
        assertEquals("OCCURRED", dto.status());
        assertEquals("1", dto.revision());
        assertEquals("GB28181", dto.protocol());
        assertEquals(NVR_ID, dto.deviceId());
        assertEquals(CH_GB_ID, dto.channelId());
        assertEquals("大门NVR", dto.deviceName());
        assertEquals("东门枪机", dto.channelName());
        assertNull(dto.sourceKey());
        assertEquals("GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2", dto.originalType());
        // 2026-12-25T18:00:00 Asia/Shanghai == 2026-12-25T10:00:00Z
        assertEquals(Instant.parse("2026-12-25T10:00:00Z").toEpochMilli(), dto.occurredTime());
        assertEquals("DEVICE", dto.timeSource());
        assertEquals(NOW.toEpochMilli(), dto.receivedTime());
        assertNull(dto.lastObservedTime());
        assertNull(dto.endedTime());
        assertNull(dto.durationMs());
        assertNull(dto.description(), "Sip-Proxy 1.8.10 must leave description=null");
        assertEquals("2", dto.sourceLevel());

        // Replaying the same packet (even with normalized SN "744523") is idempotent in V1!
        parsed.setSn("744523");
        Map<String, Object> replayPayload = JSON.parseObject(JSON.toJSONString(parsed), Map.class);
        handler.handle(received(replayPayload, NOW));
        assertEquals(1L, queryAllInSite().total());
        assertEquals(1L, publishedEvents.stream().filter(DeviceEventCommittedAppEvent.class::isInstance).count());
    }

    @Test
    @DisplayName("E03 — AlarmMethod=2/Info.AlarmType=2、缺失 Info 或仅顶层 alarmType=2 -> 0 条 V1 事件，旧告警照常落库")
    void e03NonMatchingMethodMissingInfoOrTopLevelOnlyAlarmTypeProducesZeroV1Events() {
        // 1. AlarmMethod=2, Info.AlarmType=2
        Map<String, Object> wrongMethod = Map.of(
            "cmdType", "Alarm", "sn", "10", "deviceId", CH_GB_ID,
            "alarmMethod", "2", "alarmTime", "2026-12-25T18:00:00",
            "info", Map.of("alarmType", "2")
        );
        // 2. Missing Info block
        Map<String, Object> missingInfo = Map.of(
            "cmdType", "Alarm", "sn", "11", "deviceId", CH_GB_ID,
            "alarmMethod", "5", "alarmTime", "2026-12-25T18:00:00",
            "description", "移动侦测"
        );
        // 3. Top-level alarmType=2 only (no nested Info.AlarmType)
        Map<String, Object> topLevelOnly = Map.of(
            "cmdType", "Alarm", "sn", "12", "deviceId", CH_GB_ID,
            "alarmMethod", "5", "alarmType", 2, "alarmTime", "2026-12-25T18:00:00"
        );

        handler.handle(received(wrongMethod, NOW));
        handler.handle(received(missingInfo, NOW));
        handler.handle(received(topLevelOnly, NOW));

        assertEquals(0L, queryAllInSite().total());
        verify(alarmManager, times(3)).add(any(AlarmDTO.class));
        assertEquals(3L, publishedEvents.stream().filter(AlarmCreatedEvent.class::isInstance).count());
    }

    @Test
    @DisplayName("Sip-Proxy 1.8.10 多 NVR 共享同一通道编码 -> 归属歧义整条拒收 SOURCE_DRIFT，旧告警不受影响")
    void ambiguousNvrSubChannelRejectedWithSourceDrift() {
        registrationManager.syncDeviceRegistration("GB28181", NVR_ID_2, "fp-nvr-2", ZoneId.of("Asia/Shanghai"));
        registrationManager.syncChannelRegistration("GB28181", NVR_ID_2, CH_GB_ID, "fp-ch-2");

        DeviceChannelDTO owner1 = new DeviceChannelDTO();
        owner1.setDeviceId(NVR_ID);
        owner1.setChannelId(CH_GB_ID);
        DeviceChannelDTO owner2 = new DeviceChannelDTO();
        owner2.setDeviceId(NVR_ID_2);
        owner2.setChannelId(CH_GB_ID);
        when(deviceChannelManager.listByChannelId(CH_GB_ID)).thenReturn(List.of(owner1, owner2));

        Map<String, Object> payload = Map.of(
            "cmdType", "Alarm", "sn", "88", "deviceId", CH_GB_ID,
            "alarmMethod", "5", "alarmTime", "2026-12-25T18:00:00",
            "info", Map.of("alarmType", "2")
        );
        handler.handle(received(payload, NOW));

        assertEquals(0L, queryAllInSite().total());
        assertEquals(1L, diagnostics.count(DeviceEventDiagnosticCode.SOURCE_DRIFT));
        verify(alarmManager, times(1)).add(any(AlarmDTO.class));
    }

    @Test
    @DisplayName("P2-7 — tb_device_channel 存在多父设备时，即使仅一个父设备在登记表 ACTIVE 仍须拒收 SOURCE_DRIFT")
    void ambiguousChannelInDbRejectedEvenWhenOnlyOneParentHasActiveRegistration() {
        // NVR_ID is registered in EventSourceRegistry; NVR_ID_2 is NOT registered, but both own CH_GB_ID in tb_device_channel.
        DeviceChannelDTO owner1 = new DeviceChannelDTO();
        owner1.setDeviceId(NVR_ID);
        owner1.setChannelId(CH_GB_ID);
        DeviceChannelDTO owner2 = new DeviceChannelDTO();
        owner2.setDeviceId(NVR_ID_2);
        owner2.setChannelId(CH_GB_ID);
        when(deviceChannelManager.listByChannelId(CH_GB_ID)).thenReturn(List.of(owner1, owner2));

        Map<String, Object> payload = Map.of(
            "cmdType", "Alarm", "sn", "89", "deviceId", CH_GB_ID,
            "alarmMethod", "5", "alarmTime", "2026-12-25T18:00:00",
            "info", Map.of("alarmType", "2")
        );
        handler.handle(received(payload, NOW));

        assertEquals(0L, queryAllInSite().total());
        assertEquals(1L, diagnostics.count(DeviceEventDiagnosticCode.SOURCE_DRIFT));
        verify(alarmManager, times(1)).add(any(AlarmDTO.class));
    }

    @Test
    void immutableVerifiedReceiptSurvivesQueueDelayAndMutationAndRejectsAttackerId1() {
        var body = new java.util.LinkedHashMap<>(validAlarm());
        body.put("sourceNotificationScope", "self-asserted");
        body.put("sourceNotificationId", "self-asserted");
        DeviceEvent queued = received(body, NOW.minusSeconds(3));
        body.clear();
        body.put("alarmMethod", "2");
        body.put("deviceId", "other");
        handler.handle(queued);
        DeviceEventDTO row = queryAllInSite().items().get(0);
        assertEquals(NOW.minusSeconds(3).toEpochMilli(), row.receivedTime());
        assertEquals(CH_GB_ID, row.channelId());
        assertEquals(1L, handler.motionCount(Gb28181ProtocolHandler.MotionDelivery.ACCEPTED));
        handler.handle(received(validAlarm(), NOW));
        assertEquals(1L, queryAllInSite().total());
        assertEquals(1L, handler.motionCount(Gb28181ProtocolHandler.MotionDelivery.DUPLICATE));
        verify(alarmManager, times(2)).add(any(AlarmDTO.class));
    }

    @Test
    void queuedChannelReceiptCannotCrossChannelOrParentReplacementEvenWithoutAnInvalidationMessage() {
        var delayed = received(validAlarm(), NOW.minusSeconds(3));
        registrationManager.syncChannelRegistration("GB28181", NVR_ID, CH_GB_ID, "replacement-camera");
        handler.handle(delayed);
        assertEquals(0L, queryAllInSite().total());
        registrationManager.syncDeviceRegistration("GB28181", NVR_ID, "replacement-recorder", ZoneId.of("Asia/Shanghai"));
        registrationManager.syncChannelRegistration("GB28181", NVR_ID, CH_GB_ID, "replacement-camera");
        handler.handle(delayed);
        assertEquals(0L, queryAllInSite().total());
        assertEquals(2L, diagnostics.count(DeviceEventDiagnosticCode.SOURCE_DRIFT));

        verified = new TestSession(NVR_ID, NOW.minusSeconds(1));
        bindings.registered(register(verified));
        handler.handle(received(validAlarm(), NOW));
        assertEquals(1L, queryAllInSite().total());
        verify(alarmManager, times(3)).add(any(AlarmDTO.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"endpoint", "serial", "delete", "channel-delete", "channel-move"})
    void assetReplacementWithoutAUsableSiteCannotReviveOldSessionsOrGrants(String operation) {
        JdbcTemplate db = new JdbcTemplate(dataSource);
        var before = registrationManager.resolveCurrentEventSource("GB28181", NVR_ID, CH_GB_ID).orElseThrow();
        var history = new EventResourceAclStore(db);
        var acl = new EventResourceAclManager(history, mock(UserService.class), mock(UserManager.class));
        var grant = acl.grant(PrincipalType.USER, 107, SITE_ID, ScopeType.CHANNEL,
            before.registrationId(), before.channelRegistrationId(), Effect.ALLOW);
        var originalGrant = history.findById(grant).orElseThrow();
        handler.handle(received(validAlarm(), NOW));
        var first = queryAllInSite().items().get(0);
        var payload = new java.util.LinkedHashMap<>(validAlarm());
        payload.put("sn", "82654");
        var queued = received(payload, NOW);

        // A second process updates the assets while its site is unavailable. No cache invalidation
        // is delivered to the first process. The committed registration alone must protect writes.
        var config = new EventPlatformProperties(switch (operation) {
            case "delete", "channel-move" -> "wrong-site";
            case "serial" -> "invalid site";
            default -> null;
        });
        var offline = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db), config);
        assertTrue(offline.currentSiteId().isEmpty());
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        tx.executeWithoutResult(status -> {
            if (operation.startsWith("channel-")) {
                changeChannel(offline, operation);
            } else {
                changeDevice(offline, operation);
            }
        });
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_device_registration_identity", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_channel_registration_identity", Integer.class));
        config.setSiteId(SITE_ID);
        handler.handle(queued);
        assertEquals(1L, queryAllInSite().total(), "the delayed alarm must not use the old generation");
        assertEquals(first, queryAllInSite().items().get(0));
        verify(alarmManager, times(2)).add(any(AlarmDTO.class));
        assertTrue(offline.resolveCurrentEventSource("GB28181", NVR_ID, CH_GB_ID).isEmpty());
        assertEquals(operation.startsWith("channel-"),
            offline.resolveCurrentEventSource("GB28181", NVR_ID, null).isPresent());
        var unapproved = new TestSession(NVR_ID, NOW.minusSeconds(1));
        bindings.registered(register(unapproved));
        assertTrue(unapproved.lookup == null || unapproved.lookup.apply(CH_GB_ID) == null);

        registrationManager.syncDeviceRegistration("GB28181", NVR_ID, "fp-nvr-1", ZoneId.of("Asia/Shanghai"));
        var next = registrationManager.syncChannelRegistration("GB28181", NVR_ID, CH_GB_ID, "fp-ch-1");
        assertNotEquals(before.channelRegistrationId(), next.channelRegistrationId());
        assertEquals(operation.startsWith("channel-"), before.registrationId().equals(next.registrationId()));
        assertEquals(originalGrant, history.findById(grant).orElseThrow());
        assertTrue(history.findByUniqueKey("USER", 107, SITE_ID, "CHANNEL",
            next.registrationId(), next.channelRegistrationId()).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"device", "channel", "both"})
    void partialRegistrationSchemaBlocksOnlyAffectedIdentityChanges(String missing) {
        JdbcTemplate db = new JdbcTemplate(dataSource);
        var before = registrationManager.resolveCurrentEventSource("GB28181", NVR_ID, CH_GB_ID).orElseThrow();
        if (!"device".equals(missing)) {
            db.execute("ALTER TABLE tb_channel_registration_identity RENAME TO unavailable_children");
        }
        if (!"channel".equals(missing)) {
            db.execute("ALTER TABLE tb_device_registration_identity RENAME TO unavailable_parents");
        }
        var offline = new EventRegistrationIdentityManager(new EventRegistrationIdentityStore(db), new EventPlatformProperties());
        assertTrue(offline.currentSiteId().isEmpty());
        assertTrue(offline.resolveCurrentEventSource("GB28181", NVR_ID, CH_GB_ID).isEmpty());
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var rows = mock(DeviceService.class);
        for (long id : List.of(42L, 43L)) {
            String deviceId = id == 42L ? NVR_ID : NVR_ID_2;
            db.update("INSERT INTO tb_device (id, device_id, type, ip, port, server_ip) VALUES (?, ?, 2, ?, 5060, ?)",
                id, deviceId, "192.0.2.1", "192.0.2.10");
            DeviceDO asset = new DeviceDO();
            asset.setId(id);
            asset.setType(2);
            asset.setDeviceId(deviceId);
            asset.setIp("192.0.2.1");
            when(rows.getById(id)).thenReturn(asset);
        }
        when(rows.updateById(any(DeviceDO.class))).thenAnswer(call -> {
            DeviceDO row = call.getArgument(0);
            return db.update("UPDATE tb_device SET name = COALESCE(?, name), ip = COALESCE(?, ip) WHERE id = ?",
                row.getName(), row.getIp(), row.getId()) == 1;
        });
        var assets = new DeviceManager();
        ReflectionTestUtils.setField(assets, "deviceService", rows);
        ReflectionTestUtils.setField(assets, "deviceAssembler", new DeviceAssembler());
        ReflectionTestUtils.setField(assets, "cacheManager", mock(CacheManager.class));
        ReflectionTestUtils.setField(assets, "eventRegistrations", offline);

        var edit = new DeviceDTO();
        edit.setName("renamed");
        tx.executeWithoutResult(status -> assertEquals(42L, assets.updateById(42L, edit)));
        assertEquals("renamed", db.queryForObject("SELECT name FROM tb_device WHERE id = 42", String.class));
        edit.setIp("192.0.2.2");
        tx.executeWithoutResult(status -> assertEquals(43L, assets.updateById(43L, edit)));
        assertEquals("192.0.2.2", db.queryForObject("SELECT ip FROM tb_device WHERE id = 43", String.class));
        if ("both".equals(missing)) {
            tx.executeWithoutResult(status -> assertEquals(42L, assets.updateById(42L, edit)));
            assertEquals("192.0.2.2", db.queryForObject("SELECT ip FROM tb_device WHERE id = 42", String.class));
            return;
        }

        tx.executeWithoutResult(status -> offline.markDeviceDeletedIfConfigured("ONVIF", NVR_ID));
        assertThrows(ServiceException.class, () -> tx.executeWithoutResult(status -> assets.updateById(42L, edit)));
        assertEquals("192.0.2.1", db.queryForObject("SELECT ip FROM tb_device WHERE id = 42", String.class));
        assertThrows(IllegalStateException.class,
            () -> tx.executeWithoutResult(status -> offline.markChannelDeletedForDeviceIfConfigured(NVR_ID, CH_GB_ID)));
        if ("device".equals(missing)) {
            db.execute("ALTER TABLE unavailable_parents RENAME TO tb_device_registration_identity");
        } else {
            db.execute("ALTER TABLE unavailable_children RENAME TO tb_channel_registration_identity");
        }
        assertEquals(before, registrationManager.resolveCurrentEventSource("GB28181", NVR_ID, CH_GB_ID).orElseThrow());
    }

    private void changeDevice(EventRegistrationIdentityManager offline, String operation) {
        var asset = new DeviceDO();
        asset.setId(42L);
        asset.setType(2);
        asset.setDeviceId(NVR_ID);
        asset.setIp("192.0.2.1");
        var rows = mock(DeviceService.class);
        when(rows.getById(42L)).thenReturn(asset);
        when(rows.getOne(any())).thenReturn(asset);
        when(rows.removeById(42L)).thenReturn(true);
        when(rows.updateById(any(DeviceDO.class))).thenReturn(true);
        var manager = new DeviceManager();
        ReflectionTestUtils.setField(manager, "deviceService", rows);
        ReflectionTestUtils.setField(manager, "deviceAssembler", new DeviceAssembler());
        ReflectionTestUtils.setField(manager, "cacheManager", mock(CacheManager.class));
        ReflectionTestUtils.setField(manager, "eventRegistrations", offline);
        var edit = new DeviceDTO();
        edit.setName("new label");
        assertEquals(42L, manager.updateById(42L, edit));
        assertTrue(registrationManager.resolveCurrentEventSource("GB28181", NVR_ID, null).isPresent());
        if ("delete".equals(operation)) {
            var query = new DeviceDTO();
            query.setId(42L);
            assertTrue(manager.deleteOne(query));
            return;
        }
        if ("serial".equals(operation)) {
            var identity = new DeviceDTO.ExtendInfo();
            identity.setSerialNumber("replacement");
            edit.setExtendInfo(identity);
        } else {
            edit.setIp("192.0.2.2");
        }
        assertEquals(42L, manager.updateById(42L, edit));
    }

    private void changeChannel(EventRegistrationIdentityManager offline, String operation) {
        var channel = new DeviceChannelDO();
        channel.setId(12L);
        channel.setDeviceId(NVR_ID);
        channel.setChannelId(CH_GB_ID);
        var rows = mock(DeviceChannelService.class);
        when(rows.getOne(any())).thenReturn(channel);
        when(rows.removeById(12L)).thenReturn(true);
        when(rows.updateById(any(DeviceChannelDO.class))).thenReturn(true);
        var manager = new DeviceChannelManager();
        ReflectionTestUtils.setField(manager, "deviceChannelService", rows);
        ReflectionTestUtils.setField(manager, "deviceChannelAssembler", new DeviceChannelAssembler());
        ReflectionTestUtils.setField(manager, "cacheManager", mock(CacheManager.class));
        ReflectionTestUtils.setField(manager, "redisCache", mock(RedisCache.class));
        ReflectionTestUtils.setField(manager, "eventRegistrations", offline);
        var edit = new DeviceChannelDTO();
        edit.setName("new label");
        assertEquals(12L, manager.updateById(12L, edit));
        assertTrue(registrationManager.resolveCurrentEventSource("GB28181", NVR_ID, CH_GB_ID).isPresent());
        if ("channel-move".equals(operation)) {
            edit.setDeviceId(NVR_ID_2);
            assertEquals(12L, manager.updateById(12L, edit));
        } else {
            var query = new DeviceChannelDTO();
            query.setId(12L);
            assertTrue(manager.deleteOne(query));
        }
    }

    @Test
    void noLateRegisterOrExpiredSessionMayAttachToAReplacement() {
        var beforeInventory = new TestSession(NVR_ID, NOW.minusSeconds(61));
        bindings.registered(register(beforeInventory));
        assertNull(beforeInventory.lookup);
        var queued = received(validAlarm(), NOW);
        bindings.disconnected(register(verified));
        assertFalse(verified.isCurrent());
        handler.handle(queued);
        assertEquals(0L, queryAllInSite().total());
        verify(alarmManager).add(any(AlarmDTO.class));
    }

    @Test
    void disabledOrRetryExhaustedKeepsLegacyExactlyOnceAndDoesNotRequeue() {
        var port = mock(DeviceSignalIngestPort.class, CALLS_REAL_METHODS);
        when(port.ingest(any())).thenReturn(DeviceSignalIngestResult.retryableFailure("exhausted"));
        ReflectionTestUtils.setField(handler, "deviceSignalIngestPort", port);
        var input = received(validAlarm(), NOW);
        ReflectionTestUtils.setField(handler, "motionIngestionEnabled", false);
        handler.handle(input);
        assertEquals(1L, handler.motionCount(Gb28181ProtocolHandler.MotionDelivery.DISABLED));
        ReflectionTestUtils.setField(handler, "motionIngestionEnabled", true);
        handler.handle(input);
        assertEquals(1L, handler.motionCount(Gb28181ProtocolHandler.MotionDelivery.RETRYABLE_FAILURE));
        verify(port).ingest(any());
        verify(alarmManager, times(2)).add(any(AlarmDTO.class));
        assertEquals(0L, queryAllInSite().total());
    }

    @Test
    void oldQueuedEnvelopeWithoutProofCannotBeReassignedAfterDeviceAndChannelReplacement() {
        var old = new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null,
            NOW.minusSeconds(3).toEpochMilli(), validAlarm(), "node-a");
        registrationManager.syncDeviceRegistration("GB28181", NVR_ID, "new-hardware", ZoneId.of("Asia/Shanghai"));
        registrationManager.syncChannelRegistration("GB28181", NVR_ID, CH_GB_ID, "new-channel");
        handler.handle(old);
        verify(alarmManager).add(any(AlarmDTO.class));
        assertEquals(0L, queryAllInSite().total(), "an old XML ID does not authenticate the new generation");
        assertEquals(1L, diagnostics.count(DeviceEventDiagnosticCode.REGISTRATION_IDENTITY_UNAVAILABLE));
    }

    @Test
    void untrustedNotificationIdentifiersCannotEnableId1OrFallbackToReceivedTime() {
        var payload = new java.util.LinkedHashMap<>(validAlarm());
        payload.remove("alarmTime");
        payload.put("sourceNotificationId", "not-an-adapter");
        payload.put("sourceNotificationScope", "device-claim");
        handler.handle(new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null,
            NOW.toEpochMilli(), payload, "node-a"));
        verify(alarmManager).add(any(AlarmDTO.class));
        assertEquals(0L, queryAllInSite().total());
    }

    @Test
    void onlyCommittedRegistrationsCanSupplyIngressAndLateCallbacksCannotSupplantNewerSessions() {
        var ds = dataSource;
        var transactions = new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        var rollback = new TestSession(NVR_ID, NOW.minusSeconds(4));
        transactions.executeWithoutResult(status -> {
            bindings.registered(register(rollback));
            assertNull(rollback.lookup);
            status.setRollbackOnly();
        });
        assertNull(rollback.lookup);
        assertTrue(verified.isCurrent());
        var committed = new TestSession(NVR_ID, NOW.minusSeconds(2));
        transactions.executeWithoutResult(status -> {
            bindings.registered(register(committed));
            assertNull(committed.lookup);
        });
        assertNotNull(committed.lookup.apply(CH_GB_ID));
        assertFalse(verified.isCurrent());
        var delayed = new TestSession(NVR_ID, NOW.minusSeconds(3));
        bindings.registered(register(delayed));
        assertFalse(delayed.isCurrent());
        assertTrue(committed.isCurrent());
        bindings.close();
        assertFalse(committed.isCurrent());
    }

    @Test
    void sameInstantRetransmissionUsesFrozenZoneOrExplicitOffsetAndCannotSilentlyUseReceivedTime() {
        var noZone = registrationManager.syncDeviceRegistration("GB28181", NVR_ID_2, "recorder-two", null);
        verified = new TestSession(NVR_ID_2, NOW.minusSeconds(5));
        bindings.registered(register(verified));
        var body = new java.util.LinkedHashMap<>(validAlarm());
        body.put("deviceId", NVR_ID_2);
        handler.handle(received(body, NOW));
        assertEquals(0L, queryAllInSite().total());
        body.put("alarmTime", "2026-12-25T18:00:00+08:00");
        handler.handle(received(body, NOW));
        assertEquals(1L, queryAllInSite().total());
        var first = queryAllInSite().items().get(0);
        assertEquals(NOW.minusSeconds(5).toEpochMilli(), first.occurredTime());

        var frozen = registrationManager.freezeDeviceTimeZone(noZone.registrationId(), ZoneId.of("Asia/Shanghai"));
        assertEquals(noZone.registrationId(), frozen.registrationId());
        assertTrue(frozen.authVersion() > noZone.authVersion());
        verified = new TestSession(NVR_ID_2, NOW.minusSeconds(1));
        bindings.registered(register(verified));
        body.put("alarmTime", "2026-12-25T18:00:00");
        handler.handle(received(body, NOW));
        assertEquals(1L, queryAllInSite().total());
        assertEquals(first.eventId(), queryAllInSite().items().get(0).eventId());
        assertEquals(1L, handler.motionCount(Gb28181ProtocolHandler.MotionDelivery.DUPLICATE));
        body.put("sn", "78");
        handler.handle(received(body, NOW));
        assertEquals(2L, queryAllInSite().total());
        body.put("sn", "79");
        body.put("alarmTime", "2026-12-25T10:00:00Z");
        handler.handle(received(body, NOW));
        assertEquals(3L, queryAllInSite().total());
        assertTrue(queryAllInSite().items().stream().allMatch(e ->
            e.occurredTime().equals(first.occurredTime()) && e.durationMs() == null));
        body.remove("sn");
        handler.handle(received(body, NOW));
        assertEquals(3L, queryAllInSite().total());
        assertEquals(3L, publishedEvents.stream().filter(DeviceEventCommittedAppEvent.class::isInstance).count());
        verify(alarmManager, times(6)).add(any(AlarmDTO.class));
    }

    private static Map<String, Object> validAlarm() {
        return Map.of("cmdType", "Alarm", "sn", "77", "deviceId", CH_GB_ID,
            "alarmMethod", "5", "alarmTime", "2026-12-25T18:00:00", "info", Map.of("alarmType", "2"));
    }

    @Test
    @DisplayName("E15 故障隔离 — V1 异常不阻断旧告警；旧告警异常重试不重复入账 V1 事件")
    void e15FaultIsolationBetweenLegacyAlarmAndV1Event() {
        Map<String, Object> payload = Map.of(
            "cmdType", "Alarm", "sn", "501", "deviceId", CH_GB_ID,
            "alarmMethod", "5", "alarmTime", "2026-12-25T18:00:00",
            "info", Map.of("alarmType", "2")
        );
        DeviceEvent inbound = received(payload, NOW);

        // 1. V1 failure does NOT break legacy alarm or re-run AlarmManager.add
        DeviceSignalIngestPort failingPort = mock(DeviceSignalIngestPort.class, CALLS_REAL_METHODS);
        when(failingPort.ingest(any())).thenThrow(new RuntimeException("simulated V1 failure"));
        ReflectionTestUtils.setField(handler, "deviceSignalIngestPort", failingPort);

        handler.handle(inbound);
        verify(alarmManager, times(1)).add(any(AlarmDTO.class));
        assertEquals(1L, publishedEvents.stream().filter(AlarmCreatedEvent.class::isInstance).count());

        // 2. Legacy alarm fails on first attempt, then succeeds on retry -> V1 writes ONCE and does NOT duplicate!
        ReflectionTestUtils.setField(handler, "deviceSignalIngestPort", eventManager);
        when(alarmManager.add(any(AlarmDTO.class)))
            .thenThrow(new RuntimeException("simulated legacy alarm DB timeout"))
            .thenReturn(202L);

        assertThrows(RuntimeException.class, () -> handler.handle(inbound));
        assertEquals(1L, queryAllInSite().total(), "V1 committed on first attempt despite legacy failure");

        // Upstream retries the exact same GB28181 alarm packet -> legacy succeeds, V1 deduplicates!
        handler.handle(inbound);
        assertEquals(1L, queryAllInSite().total(), "V1 must NOT duplicate on retry after legacy alarm failure");
        assertEquals(1L, publishedEvents.stream().filter(DeviceEventCommittedAppEvent.class::isInstance).count());
    }

    @Test
    void frozenSdkAlarmCrossesBothForwardersWithExactlyOneReceiptAndOneDurableEvent() throws Exception {
        String sender = "34020000001110000001";
        String channel = "34020000001320000009";
        Instant receivedAt = Instant.parse("2026-12-26T09:00:04.123456789Z");
        var session = new TestSession(sender, receivedAt.minusSeconds(4));
        registrationManager.syncDeviceRegistration("GB28181", sender, "bound-parent", null);
        registrationManager.syncChannelRegistration("GB28181", sender, channel, "bound-child");
        var owner = new DeviceChannelDTO();
        owner.setDeviceId(sender);
        owner.setChannelId(channel);
        when(deviceChannelManager.listByChannelId(channel)).thenReturn(List.of(owner));
        var login = mock(DeviceRegisterService.class);
        when(login.login(any())).thenReturn(AjaxResult.success());
        ReflectionTestUtils.setField(handler, "deviceRegisterService", login);

        var dispatch = new InboundEventDispatcher(List.of(handler));
        var fallback = new VoglanderBusinessNotifierFallback();
        ReflectionTestUtils.setField(fallback, "dispatcher", dispatch);
        var props = new GatewayProperties();
        var forwarder = new Gb28181EventForwarder(fallback, null, props, null);
        forwarder.onDeviceRegister(sender, null, session);
        assertNotNull(session.lookup);
        var resource = new org.springframework.core.io.ClassPathResource("protocol/device-event/v1/gb28181/alarm.xml");
        byte[] bytes = resource.getContentAsByteArray();
        assertEquals("cb0fce2d6d3a209dbbefefa1d5ee6d01907f7023f1fedcdb3e967ed871c9dc1e",
            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
        DeviceAlarmNotify xml = (DeviceAlarmNotify) JAXBContext.newInstance(DeviceAlarmNotify.class)
            .createUnmarshaller().unmarshal(new java.io.ByteArrayInputStream(bytes));
        var receipt = new GbAlarmReceipt(receivedAt, session, xml.getDeviceId(), xml.getSn(), text(xml.getAlarmMethod()),
            text(xml.getInfo().getAlarmType()), text(xml.getAlarmTime()), text(xml.getAlarmPriority()), session.lookup.apply(channel));
        forwarder.onAlarmNotify(xml.getDeviceId(), xml, receipt);
        var row = queryAllInSite().items().get(0);
        assertEquals(sender, row.deviceId());
        assertEquals(channel, row.channelId());
        assertEquals(receivedAt.toEpochMilli(), row.receivedTime());
        assertEquals(receivedAt.minusSeconds(3).toEpochMilli(), row.occurredTime());
        assertEquals(receipt.receivedAt().toString(), eventStore.findEventById(row.eventId()).orElseThrow().receivedAt());
        var shards = new ShardDispatcher(1, dispatch);
        try {
            var primary = new VoglanderBusinessNotifier();
            ReflectionTestUtils.setField(primary, "shardDispatcher", shards);
            new Gb28181EventForwarder(primary, null, props, null).onAlarmNotify(xml.getDeviceId(), xml, receipt);
        } finally {
            shards.shutdown();
        }
        assertEquals(1L, queryAllInSite().total());
        assertEquals(1L, handler.motionCount(Gb28181ProtocolHandler.MotionDelivery.DUPLICATE));
        verify(alarmManager, times(2)).add(any(AlarmDTO.class));
        assertEquals(1L, publishedEvents.stream().filter(DeviceEventCommittedAppEvent.class::isInstance).count());
    }

    @Test
    @DisplayName("ONVIF V1 失败关闭门禁 — 显式拒绝启用并记录脱敏 LOSSLESS_INPUT_UNAVAILABLE")
    void onvifV1IngestionGateFailsClosedWithSanitizedDiagnostics() {
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        OnvifV1IngestionGate gate = new OnvifV1IngestionGate(diagnostics, fixedClock);

        assertFalse(gate.isFormalOnvifV1Enabled());
        String rawRegId = "0123456789abcdef0123456789abcdef";
        OnvifV1IngestionGate.GateDecision decision = gate.checkEnablement(SITE_ID, rawRegId, NOW);
        assertFalse(decision.enabled());
        assertEquals(DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE, decision.diagnosticCode());
        assertEquals(1L, diagnostics.count(DeviceEventDiagnosticCode.LOSSLESS_INPUT_UNAVAILABLE));

        DeviceEventDiagnostics.DiagnosticRecord rec = diagnostics.recentRecords().get(diagnostics.recentRecords().size() - 1);
        assertEquals(DeviceEventDiagnostics.sha256RawUtf8(SITE_ID), rec.siteIdDigest());
        assertEquals(DeviceEventDiagnostics.sha256RawUtf8(rawRegId), rec.registrationIdDigest());
        assertFalse(rec.siteIdDigest().contains(SITE_ID));
        assertFalse(rec.registrationIdDigest().contains(rawRegId));
        assertEquals("ONVIF", rec.protocol());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> gate.assertEnabledOrThrow(SITE_ID, rawRegId));
        assertTrue(ex.getMessage().contains("LOSSLESS_INPUT_UNAVAILABLE"));
        assertNotNull(rec.reason());
    }

    private DeviceEventPageDTO queryAllInSite() {
        AuthorizedScope scope = new AuthorizedScope(
            ScopeMode.ALL_IN_SITE, SITE_ID, Set.of(), Set.of(), Set.of(), Set.of());
        return eventManager.queryAuthorizedPage(
            new DeviceEventQueryDTO(SITE_ID, null, null, null, null, null, null, null, null, 1, 50), scope);
    }
}
