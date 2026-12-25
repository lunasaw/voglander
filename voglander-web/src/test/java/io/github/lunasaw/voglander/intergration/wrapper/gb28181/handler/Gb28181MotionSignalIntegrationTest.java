package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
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
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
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

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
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
        registrationManager = new EventRegistrationIdentityManager(regStore, props, fixedClock);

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
        DeviceEvent inbound = new DeviceEvent("gb28181", "Notify", "Alarm", parsed.getDeviceId(), null,
            NOW.toEpochMilli(), payload, "node-1");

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
        handler.handle(new DeviceEvent("gb28181", "Notify", "Alarm", parsed.getDeviceId(), null,
            NOW.toEpochMilli(), replayPayload, "node-1"));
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

        handler.handle(new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null, NOW.toEpochMilli(), wrongMethod, "node-1"));
        handler.handle(new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null, NOW.toEpochMilli(), missingInfo, "node-1"));
        handler.handle(new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null, NOW.toEpochMilli(), topLevelOnly, "node-1"));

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
        handler.handle(new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null, NOW.toEpochMilli(), payload, "node-1"));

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
        handler.handle(new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null, NOW.toEpochMilli(), payload, "node-1"));

        assertEquals(0L, queryAllInSite().total());
        assertEquals(1L, diagnostics.count(DeviceEventDiagnosticCode.SOURCE_DRIFT));
        verify(alarmManager, times(1)).add(any(AlarmDTO.class));
    }

    @Test
    @DisplayName("E15 故障隔离 — V1 异常不阻断旧告警；旧告警异常重试不重复入账 V1 事件")
    void e15FaultIsolationBetweenLegacyAlarmAndV1Event() {
        Map<String, Object> payload = Map.of(
            "cmdType", "Alarm", "sn", "501", "deviceId", CH_GB_ID,
            "alarmMethod", "5", "alarmTime", "2026-12-25T18:00:00",
            "info", Map.of("alarmType", "2")
        );
        DeviceEvent inbound = new DeviceEvent("gb28181", "Notify", "Alarm", CH_GB_ID, null, NOW.toEpochMilli(), payload, "node-1");

        // 1. V1 failure does NOT break legacy alarm or re-run AlarmManager.add
        DeviceSignalIngestPort failingPort = mock(DeviceSignalIngestPort.class);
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
