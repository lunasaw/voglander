package io.github.lunasaw.voglander.web.api.sse;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitterTestCapture;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gbproxy.server.api.ingress.GbAlarmReceipt;
import io.github.lunasaw.gbproxy.server.api.ingress.GbRegistrationSession;
import io.github.lunasaw.sipgateway.core.config.GatewayProperties;
import io.github.lunasaw.sipgateway.gb28181.forwarder.Gb28181EventForwarder;
import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.service.device.DeviceRegisterService;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.Gb28181MotionSignalNormalizer;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.Gb28181ProtocolHandler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.GbRegistrationBindings;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier.VoglanderBusinessNotifierFallback;
import io.github.lunasaw.voglander.manager.domaon.dto.AlarmDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.event.DeviceEventCanonicalCodec;
import io.github.lunasaw.voglander.manager.event.DeviceEventClockValidator;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;
import io.github.lunasaw.voglander.manager.event.DeviceEventStateMachine;
import io.github.lunasaw.voglander.manager.event.EventPlatformProperties;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.Effect;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.PrincipalType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager.ScopeType;
import io.github.lunasaw.voglander.manager.event.EventResourceAclManager;
import io.github.lunasaw.voglander.manager.event.InboundEventDispatcher;
import io.github.lunasaw.voglander.common.event.AlarmCreatedEvent;
import io.github.lunasaw.voglander.support.LegacyAlarmFixture;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeNotifyPublisher;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeEventBridge;
import io.github.lunasaw.voglander.service.live.LiveStreamEventListener;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService;
import io.github.lunasaw.voglander.service.sse.DeviceEventSseBridge;
import io.github.lunasaw.voglander.service.sse.DeviceEventSseDeploymentGuard;
import io.github.lunasaw.voglander.service.sse.LocalSseEventBus;
import io.github.lunasaw.voglander.service.sse.RedisBackedSseEventBus;
import io.github.lunasaw.voglander.service.sse.SseDeliveryAuthorizer.DeliveryDecision;
import io.github.lunasaw.voglander.service.sse.SseDeliveryAuthorizer;
import io.github.lunasaw.voglander.service.sse.SseDomainMetrics;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.sse.SseSubscriptionContext;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.event.assembler.DeviceEventWebAssembler;
import io.github.lunasaw.voglander.web.api.event.controller.DeviceEventController;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.api.sse.controller.SseController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import jakarta.xml.bind.JAXBContext;

@DisplayName("PR-6 Device Event V1.0 SSE Upgrades, Bridge & Multi-Node Deployment Guard (E13/E27/E28/E30)")
class DeviceEventSseContractTest {

    private static final ObjectMapper JACKSON = new ObjectMapper();
    private static final String SITE_ID = "site-shanghai-01";
    private static final String DEVICE_ID = "34020000001320000011";
    private static final String CHANNEL_ID_1 = "34020000001320000001";
    private static final String CHANNEL_ID_2 = "34020000001320000002";
    private static final String ONVIF_TOPIC_URI = "http://www.onvif.org/ver10/topics";
    private static final String ONVIF_TOPIC_PATH = "RuleEngine/CellMotionDetector/Motion";
    private static final String ONVIF_ORIGINAL_TYPE = "ONVIF/" + ONVIF_TOPIC_URI + "/" + ONVIF_TOPIC_PATH;
    private static final String GB_ORIGINAL_TYPE = "GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2";
    private static final List<NameValuePair> LOCKED_SOURCES = List.of(
        new NameValuePair("Rule", "MyMotionDetectorRule"),
        new NameValuePair("VideoSourceConfigurationToken", "VSC_1")
    );

    @TempDir
    Path tempDir;

    private MutableClock clock;
    private JdbcTemplate jdbc;
    private DeviceEventStore eventStore;
    private EventRegistrationIdentityManager regManager;
    private LeaseAwareRegistry registry;
    private EventResourceAclManager aclManager;
    private DeviceEventManager eventManager;
    private SseDeliveryAuthorizer authorizer;
    private LocalSseEventBus localBus;
    private DeviceEventSseBridge sseBridge;
    private AuthService authService;
    private MockMvc mvc;

    private final Map<Long, UserDTO> users = new LinkedHashMap<>();
    private final Map<Long, Set<String>> activeRolePermissions = new HashMap<>();
    private final Set<String> revokedSessions = new HashSet<>();

    private String siteAdminToken;
    private String siteAdminSid;
    private String noPermToken;
    private String channel1OnlyToken;
    private String channel1OnlySid;

    private ResolvedEventSource onvifChannel1Reg;
    private ResolvedEventSource gbChannel1Reg;
    private ResolvedEventSource gbChannel2Reg;
    private ResolvedEventSource gbDeviceOnlyReg;

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            current.set(instant);
        }

        void advance(Duration duration) {
            current.updateAndGet(now -> now.plus(duration));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static final class LeaseAwareRegistry implements EventSourceRegistry {
        private final EventRegistrationIdentityManager delegate;
        private ActiveSubscription wildcardLease;

        LeaseAwareRegistry(EventRegistrationIdentityManager delegate) {
            this.delegate = delegate;
        }

        void setWildcardLease(String subscriptionEpoch, Instant expiresAt) {
            this.wildcardLease = new ActiveSubscription("wildcard", subscriptionEpoch, "node-1", expiresAt);
        }

        @Override
        public Optional<String> currentSiteId() {
            return delegate.currentSiteId();
        }

        @Override
        public Optional<ResolvedEventSource> resolveEventSource(String deviceId, String channelId,
                                                                String registrationId, String channelRegistrationId) {
            return delegate.resolveEventSource(deviceId, channelId, registrationId, channelRegistrationId);
        }

        @Override
        public Optional<ResolvedEventSource> resolveCurrentEventSource(String protocol, String deviceId, String channelId) {
            return delegate.resolveCurrentEventSource(protocol, deviceId, channelId);
        }

        @Override
        public Optional<SubscriptionWrite.Window> authorizeSubscription(SubscriptionWrite write) {
            ActiveSubscription fixture = wildcardLease;
            return Optional.ofNullable(fixture).map(lease -> new SubscriptionWrite.Window(
                lease.subscriptionEpoch(), write.processingTime(), lease.leaseExpiresAt()));
        }

        @Override
        public Optional<ActiveSubscription> currentSubscription(String sourceId) {
            return Optional.ofNullable(wildcardLease);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        clock = new MutableClock(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));

        Path dbFile = tempDir.resolve("device-event-sse.db");
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + dbFile + "?busy_timeout=10000");
        ds.setDriverClassName("org.sqlite.JDBC");
        SqliteSchemaInitializer init = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(init, "dataSource", ds);
        init.initSchemaIfEmpty();

        jdbc = new JdbcTemplate(ds);
        jdbc.execute("PRAGMA foreign_keys = ON");
        // Keep this fixture focused on explicit user/channel grants. The
        // 1.0.56 schema migration seeds a system-administrator SITE ACL for
        // every registration, which otherwise makes row-count assertions
        // depend on the production bootstrap role.
        jdbc.update("DELETE FROM tb_event_resource_acl");
        jdbc.update("UPDATE tb_role SET status = 0 WHERE role_name = ?", "系统管理员");

        EventPlatformProperties platformProperties = new EventPlatformProperties(SITE_ID);
        EventRegistrationIdentityStore regStore = new EventRegistrationIdentityStore(jdbc);
        regManager = new EventRegistrationIdentityManager(regStore, platformProperties, clock);
        registry = new LeaseAwareRegistry(regManager);
        registry.setWildcardLease("sub-epoch-1", clock.instant().plus(Duration.ofHours(4)));

        EventResourceAclStore aclStore = new EventResourceAclStore(jdbc);
        UserService userService = mock(UserService.class);
        UserManager userManager = mock(UserManager.class);

        when(userService.getUserBySession(anyLong(), anyString())).thenAnswer(inv -> {
            long uid = inv.getArgument(0);
            String sid = inv.getArgument(1);
            if (revokedSessions.contains(sid)) {
                return null;
            }
            return users.get(uid);
        });
        when(userManager.hasActiveRolePermission(anyLong(), anyString())).thenAnswer(inv -> {
            long uid = inv.getArgument(0);
            String perm = inv.getArgument(1);
            return activeRolePermissions.getOrDefault(uid, Set.of()).contains(perm);
        });

        aclManager = new EventResourceAclManager(aclStore, userService, userManager, clock);
        eventStore = new DeviceEventStore(jdbc);

        // Wire ApplicationEventPublisher -> DeviceEventSseBridge
        AtomicReference<DeviceEventSseBridge> bridgeRef = new AtomicReference<>();
        ApplicationEventPublisher appEventPublisher = event -> {
            if (event instanceof DeviceEventCommittedAppEvent committed && bridgeRef.get() != null) {
                bridgeRef.get().onCommitted(committed);
            }
        };

        DeviceEventCanonicalCodec codec = new DeviceEventCanonicalCodec();
        DeviceEventClockValidator clockValidator = new DeviceEventClockValidator();
        DeviceEventStateMachine stateMachine = new DeviceEventStateMachine(codec);
        DeviceEventDiagnostics diagnostics = new DeviceEventDiagnostics();

        eventManager = new DeviceEventManager(
            eventStore,
            registry,
            stateMachine,
            codec,
            clockValidator,
            diagnostics,
            appEventPublisher,
            clock,
            3,
            0L,
            millis -> { }
        );

        authorizer = new SseDeliveryAuthorizer(aclManager, eventManager, clock);
        localBus = new LocalSseEventBus(authorizer);
        DeviceEventSseDeploymentGuard singleNodeGuard = new DeviceEventSseDeploymentGuard(
            "single-node", "local", true, localBus);
        singleNodeGuard.verifyStartupConfiguration();
        sseBridge = new DeviceEventSseBridge(localBus, singleNodeGuard);
        bridgeRef.set(sseBridge);

        authService = mock(AuthService.class);
        when(authService.getUserByToken(anyString())).thenAnswer(inv -> {
            String token = inv.getArgument(0);
            JwtUtils.Session s = JwtUtils.parseSession(token);
            if (s == null || revokedSessions.contains(s.id()) || !s.expiration().isAfter(clock.instant())) {
                return null;
            }
            UserDTO user = users.get(s.userId());
            if (user == null || !Integer.valueOf(1).equals(user.getStatus())) {
                return null;
            }
            return user;
        });

        // Register devices & channels
        regManager.syncDeviceRegistration("ONVIF", DEVICE_ID, "onvif-ep-v1", ZoneOffset.UTC);
        onvifChannel1Reg = regManager.syncChannelRegistration("ONVIF", DEVICE_ID, CHANNEL_ID_1, "onvif-ch1-v1");
        gbDeviceOnlyReg = regManager.syncDeviceRegistration("GB28181", DEVICE_ID, "gb-ep-v1", ZoneOffset.UTC);
        gbChannel1Reg = regManager.syncChannelRegistration("GB28181", DEVICE_ID, CHANNEL_ID_1, "gb-ch1-v1");
        gbChannel2Reg = regManager.syncChannelRegistration("GB28181", DEVICE_ID, CHANNEL_ID_2, "gb-ch2-v1");

        // Users & sessions
        Instant issued = clock.instant();

        registerUser(101L, "siteAdmin", 1, List.of(role(11L, 1)), Set.of(DeviceEventQueryService.REQUIRED_PERMISSION));
        siteAdminSid = "sid-admin-101";
        siteAdminToken = JwtUtils.generateAccessToken(101L, "siteAdmin", siteAdminSid, issued);
        aclManager.grant(PrincipalType.USER, 101L, SITE_ID, ScopeType.SITE, null, null, Effect.ALLOW);

        registerUser(102L, "noPermUser", 1, List.of(role(12L, 1)), Set.of("Device:Live:View"));
        noPermToken = JwtUtils.generateAccessToken(102L, "noPermUser", "sid-noperm-102", issued);
        aclManager.grant(PrincipalType.USER, 102L, SITE_ID, ScopeType.SITE, null, null, Effect.ALLOW);

        registerUser(103L, "channel1User", 1, List.of(role(13L, 1)), Set.of(DeviceEventQueryService.REQUIRED_PERMISSION));
        channel1OnlySid = "sid-ch1-103";
        channel1OnlyToken = JwtUtils.generateAccessToken(103L, "channel1User", channel1OnlySid, issued);
        aclManager.grant(PrincipalType.USER, 103L, SITE_ID, ScopeType.CHANNEL,
            gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId(), Effect.ALLOW);
        aclManager.grant(PrincipalType.USER, 103L, SITE_ID, ScopeType.CHANNEL,
            onvifChannel1Reg.registrationId(), onvifChannel1Reg.channelRegistrationId(), Effect.ALLOW);

        SseController rawController = new SseController(localBus, new AuthenticatedUserResolver(authService), singleNodeGuard);
        mvc = standaloneSetup(advised(rawController))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
    }

    private static Object advised(Object target) {
        AspectJProxyFactory proxy = new AspectJProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        return proxy.getProxy();
    }

    private void registerUser(long id, String username, int status, List<RoleDTO> roles, Set<String> perms) {
        UserDTO user = new UserDTO();
        user.setId(id);
        user.setUsername(username);
        user.setStatus(status);
        user.setRoles(roles);
        user.setPermissions(new ArrayList<>(perms));
        users.put(id, user);
        activeRolePermissions.put(id, new HashSet<>(perms));
    }

    private static RoleDTO role(long id, int status) {
        RoleDTO r = new RoleDTO();
        r.setId(id);
        r.setStatus(status);
        return r;
    }

    // =========================================================================
    // Upgrade 1: Headers, query token + Bearer auth, 401 legacy, 403 event prefix
    // =========================================================================

    @Test
    @DisplayName("Upgrade 1: explicit SSE headers (Content-Type, Cache-Control, X-Accel-Buffering) with query token and Bearer")
    void subscribeSetsRequiredSseHeadersForQueryTokenAndBearer() throws Exception {
        MvcResult queryResult = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "event.created,event.updated")
                .param("token", siteAdminToken)
                .header("Accept", "text/event-stream")
                .header("Last-Event-ID", "6f5a0e2b49d246a0b6ebf5f8899b3a11:1"))
            .andReturn();

        assertEquals(200, queryResult.getResponse().getStatus());
        assertTrue(queryResult.getRequest().isAsyncStarted());
        assertEquals("text/event-stream;charset=UTF-8", queryResult.getResponse().getContentType());
        assertEquals("no-store", queryResult.getResponse().getHeader("Cache-Control"));
        assertEquals("no", queryResult.getResponse().getHeader("X-Accel-Buffering"));
        assertEquals(0, queryResult.getResponse().getContentAsByteArray().length,
            "Last-Event-ID must never trigger server-side event replay");

        MvcResult bearerResult = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "event.created")
                .header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", "text/event-stream"))
            .andReturn();

        assertEquals(200, bearerResult.getResponse().getStatus());
        assertTrue(bearerResult.getRequest().isAsyncStarted());
        assertEquals("text/event-stream;charset=UTF-8", bearerResult.getResponse().getContentType());
        assertEquals("no-store", bearerResult.getResponse().getHeader("Cache-Control"));
        assertEquals("no", bearerResult.getResponse().getHeader("X-Accel-Buffering"));
    }

    @Test
    @DisplayName("Upgrade 1: unauthenticated SSE keeps legacy 401/600106 JSON even with Accept: text/event-stream and AOP")
    void unauthenticatedSseReturnsLegacy401Json() throws Exception {
        for (var req : List.of(
            get("/api/v1/stream/events").header("Accept", "text/event-stream"),
            get("/api/v1/stream/events").param("topics", "event").header("Accept", "text/event-stream"),
            get("/api/v1/stream/events").header("Authorization", "Basic dXNlcjpwYXNz").header("Accept", "text/event-stream"),
            get("/api/v1/stream/events").param("token", "invalid-token").header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", "text/event-stream")
        )) {
            MvcResult result = mvc.perform(req).andReturn();
            assertEquals(401, result.getResponse().getStatus());
            assertFalse(result.getRequest().isAsyncStarted());
            assertTrue(result.getResponse().getContentType().startsWith("application/json"));
            JsonNode body = JACKSON.readTree(result.getResponse().getContentAsByteArray());
            assertEquals(600106, body.required("code").asInt());
            assertFalse(body.has("data"));
        }
        assertEquals(0, localBus.emitterCount());
    }

    @Test
    @DisplayName("Upgrade 1: forbidden event namespace prefixes return 403/403 JSON with Accept: text/event-stream and AOP")
    void forbiddenEventNamespacePrefixesRejectedWith403JsonEvenUnderEventStreamAccept() throws Exception {
        List<String> forbiddenTopics = List.of(
            "event",
            "event.",
            "event.*",
            "event.created.*",
            "event.updated.*",
            "event.created.sub",
            "event.deleted",
            "device,event",
            "device,event.*",
            "device, event.created, event.deleted",
            "live, event "
        );

        for (String topics : forbiddenTopics) {
            MvcResult result = mvc.perform(get("/api/v1/stream/events")
                    .param("topics", topics)
                    .header("Authorization", "Bearer " + siteAdminToken)
                    .header("Accept", "text/event-stream"))
                .andReturn();

            assertEquals(403, result.getResponse().getStatus(), "Expected 403 for topics=" + topics);
            assertFalse(result.getRequest().isAsyncStarted(), "Must not open async stream for topics=" + topics);
            assertEquals("application/json;charset=UTF-8", result.getResponse().getContentType(),
                "Must force application/json even with Accept: text/event-stream for topics=" + topics);
            assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
            JsonNode body = JACKSON.readTree(result.getResponse().getContentAsByteArray());
            assertEquals(403, body.required("code").asInt());
            assertFalse(body.required("msg").asText().isBlank());
            assertFalse(body.has("data"), "Error response must not include data field");
            assertEquals(2, body.size());
        }
        assertEquals(0, localBus.emitterCount(), "Rejected subscriptions must never register emitters");
    }

    @Test
    @DisplayName("Upgrade 1 & E13: exact event.created opens without Device:Device:Query; legacy frames flow, event frames drop")
    void openConnectWithoutDeviceQueryPermissionKeepsLegacyFlowingAndDropsEvents() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "device,event.created")
                .param("token", noPermToken)
                .header("Accept", "text/event-stream"))
            .andReturn();

        assertEquals(200, result.getResponse().getStatus());
        assertTrue(result.getRequest().isAsyncStarted());
        assertEquals(1, localBus.emitterCount());

        // Legacy topic flows without id:
        localBus.publish(new SseEvent("device.online", Map.of("deviceId", DEVICE_ID)));
        String afterLegacy = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(afterLegacy.contains("event:device.online"));
        assertTrue(afterLegacy.contains(DEVICE_ID));
        assertFalse(afterLegacy.contains("id:"), "Legacy topics must omit id: line (API-01)");

        // Commit a real GB28181 device perception event -> afterCommit -> bridge -> localBus
        DeviceSignalIngestResult ingest = ingestGbSignal(gbChannel1Reg, "9101",
            clock.instant().minusSeconds(5));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, ingest.status(), ingest.reason());

        String afterEvent = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(afterEvent.contains("event.created"), "User without Device:Device:Query must not receive event.created");
        assertEquals(1, localBus.emitterCount(), "Dropping unauthorized event frame must NOT disconnect mixed stream");

        // Another legacy frame still arrives on the open connection
        localBus.publish(new SseEvent("device.offline", Map.of("deviceId", DEVICE_ID)));
        assertTrue(result.getResponse().getContentAsString(StandardCharsets.UTF_8).contains("event:device.offline"));
    }

    // =========================================================================
    // Upgrade 2 & 4: End-to-end afterCommit bridge, wire framing & SharedApifox alignment
    // =========================================================================

    @Test
    @DisplayName("Upgrade 2 & 4: DeviceEventManager -> afterCommit -> DeviceEventSseBridge -> SSE wire format & SharedApifox alignment")
    void endToEndAfterCommitBridgeEmitsExactWireFormatAndAlignsSharedApifox() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "event.created,event.updated")
                .header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", "text/event-stream"))
            .andReturn();
        assertEquals(200, result.getResponse().getStatus());

        // 1. Heartbeat ping keeps empty data: and no id:
        localBus.heartbeat();

        // 2. ONVIF ACTIVE (rev 1 -> event.created) -> duplicate (no SSE) -> ACTIVE rev 2 -> ENDED rev 3 (event.updated)
        Instant t1 = clock.instant().minusSeconds(10);
        Instant t2 = clock.instant().minusSeconds(6);
        Instant t3 = clock.instant().minusSeconds(2);

        DeviceSignalIngestResult r1 = ingestOnvifSignal(DeviceSignalTypeEnum.ACTIVE, true, t1, "1");
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r1.status(), r1.reason());
        String eventId = r1.eventId();
        assertEquals(1L, r1.eventRevision());

        // Duplicate replay must emit ZERO SSE frames
        DeviceSignalIngestResult dup = ingestOnvifSignal(DeviceSignalTypeEnum.ACTIVE, true, t1, "1");
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, dup.status());

        // Internal-only sequence advance (same observed time -> OBSERVED) must emit ZERO SSE frames
        DeviceSignalIngestResult observed = ingestOnvifSignal(DeviceSignalTypeEnum.ACTIVE, true, t1, "2");
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, observed.status(), observed.reason());
        assertEquals(1L, observed.eventRevision());

        // Advance observed time -> rev 2 (event.updated)
        DeviceSignalIngestResult r2 = ingestOnvifSignal(DeviceSignalTypeEnum.ACTIVE, true, t2, "3");
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r2.status(), r2.reason());
        assertEquals(2L, r2.eventRevision());

        // End motion -> rev 3 (event.updated)
        DeviceSignalIngestResult r3 = ingestOnvifSignal(DeviceSignalTypeEnum.INACTIVE, false, t3, "4");
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r3.status(), r3.reason());
        assertEquals(3L, r3.eventRevision());

        String wire = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<ParsedSseFrame> frames = parseSseFrames(wire);
        assertEquals(4, frames.size(), "Expected ping + rev1 + rev2 + rev3 only; actual wire:\n" + wire);

        // Frame 0: ping
        assertEquals("ping", frames.get(0).event());
        assertEquals(null, frames.get(0).id());
        assertEquals("", frames.get(0).data());

        // Frame 1: event.created rev 1
        assertDeviceEventFrame(frames.get(1), "event.created", eventId, "1");
        // Frame 2: event.updated rev 2
        assertDeviceEventFrame(frames.get(2), "event.updated", eventId, "2");
        // Frame 3: event.updated rev 3
        assertDeviceEventFrame(frames.get(3), "event.updated", eventId, "3");

        // Verify alignment with locked SharedApifox binding device-event.v1.stream.events (mock 17932079)
        SharedApifox.Response shared = SharedApifox.response(
            "device-event.v1.stream.events", "GET", "/api/v1/stream/events");
        assertEquals(200, shared.status());
        List<ParsedSseFrame> contractFrames = parseSseFrames(shared.body());
        assertEquals(2, contractFrames.size());
        assertEquals(contractFrames.get(0).event(), frames.get(0).event());
        assertEquals(contractFrames.get(0).data(), frames.get(0).data());
        assertEquals(contractFrames.get(1).event(), frames.get(3).event());
        assertTrue(contractFrames.get(1).id().matches("^[0-9a-f]{32}:[0-9]+$"));
        assertTrue(frames.get(3).id().matches("^[0-9a-f]{32}:[0-9]+$"));

        JsonNode contractData = JACKSON.readTree(contractFrames.get(1).data());
        JsonNode actualData = JACKSON.readTree(frames.get(3).data());
        assertEquals(fieldNames(contractData), fieldNames(actualData),
            "Wire JSON data keys must strictly match SharedApifox device-event.v1.stream.events");
        assertEquals(contractData.required("eventType").asText(), actualData.required("eventType").asText());
        assertEquals(contractData.required("revision").asText(), actualData.required("revision").asText());
        assertTrue(actualData.required("revision").isTextual());
    }

    private DeviceEventManager publishingWriter(DeviceEventStore store, DeviceEventSseBridge bridge) {
        DeviceEventCanonicalCodec codec = new DeviceEventCanonicalCodec();
        return new DeviceEventManager(store, registry, new DeviceEventStateMachine(codec), codec,
            new DeviceEventClockValidator(), new DeviceEventDiagnostics(),
            event -> bridge.onCommitted((DeviceEventCommittedAppEvent) event), clock, 3, 0L, millis -> { });
    }

    private void assertBusinessRows(int rows) {
        assertEquals(rows, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_source_state", Integer.class));
        assertEquals(rows, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event", Integer.class));
        assertEquals(rows, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal", Integer.class));
    }

    @Test
    void frozenAlarmToCommittedFrameAndAuthorizedReadbackAcrossReconnectAndRevocation() throws Exception {
        var receivedAt = Instant.parse("2026-12-26T09:00:04.123456789Z");
        var sender = "34020000001110000001";
        var channel = "34020000001320000009";
        var registrations = new EventRegistrationIdentityManager(
            new EventRegistrationIdentityStore(jdbc), new EventPlatformProperties(SITE_ID),
            Clock.fixed(receivedAt.minusSeconds(10), ZoneOffset.UTC));
        registrations.syncDeviceRegistration("GB28181", sender, "confirmed", null);
        var target = registrations.syncChannelRegistration("GB28181", sender, channel, "confirmed-child");
        var grant = aclManager.grant(PrincipalType.ROLE, 13L, SITE_ID, ScopeType.CHANNEL,
            target.registrationId(), target.channelRegistrationId(), Effect.ALLOW);
        var bindings = new GbRegistrationBindings(registrations);
        var session = mock(GbRegistrationSession.class);
        var lookup = new AtomicReference<java.util.function.Function<String, ?>>();
        when(session.senderId()).thenReturn(sender);
        when(session.isCurrent()).thenReturn(true);
        when(session.receivedAt()).thenReturn(receivedAt.minusSeconds(4));
        when(session.expiresAt()).thenReturn(receivedAt.plusSeconds(3600));
        when(session.generation()).thenReturn(java.util.UUID.randomUUID());
        when(session.bind(any())).thenAnswer(call -> lookup.compareAndSet(null, call.getArgument(0)));

        var owner = new DeviceChannelDTO();
        owner.setDeviceId(sender);
        owner.setChannelId(channel);
        var channels = mock(DeviceChannelManager.class);
        when(channels.listByChannelId(channel)).thenReturn(List.of(owner));
        var login = mock(DeviceRegisterService.class);
        when(login.login(any())).thenReturn(AjaxResult.success());
        var codec = new DeviceEventCanonicalCodec();
        var problems = new DeviceEventDiagnostics();
        var validator = new DeviceEventClockValidator();
        var writer = new DeviceEventManager(eventStore, registrations, new DeviceEventStateMachine(codec),
            codec, validator, problems, event -> sseBridge.onCommitted((DeviceEventCommittedAppEvent)event),
            clock, 3, 0L, millis -> {});
        var handler = new Gb28181ProtocolHandler();
        var alarms = new LegacyAlarmFixture(jdbc.getDataSource());
        var legacy = alarms.manager();
        var publisher = mock(CascadeNotifyPublisher.class);
        var cascade = new CascadeEventBridge(publisher);
        var listener = new LiveStreamEventListener();
        ReflectionTestUtils.setField(listener, "sseEventBus", localBus);
        var legacyStream = mvc.perform(get("/api/v1/stream/events").param("topics", "alarm.new")
            .param("token", noPermToken).header("Accept", "text/event-stream")).andReturn();
        assertEquals(200, legacyStream.getResponse().getStatus());
        ReflectionTestUtils.setField(handler, "deviceRegisterService", login);
        ReflectionTestUtils.setField(handler, "alarmManager", legacy);
        ReflectionTestUtils.setField(handler, "subscriptionManager", mock(DeviceSubscriptionManager.class));
        ReflectionTestUtils.setField(handler, "eventPublisher", (ApplicationEventPublisher)event -> {
            if (event instanceof AlarmCreatedEvent created) {
                listener.onAlarmCreated(created);
                cascade.onAlarm(created);
            }
        });
        ReflectionTestUtils.setField(handler, "registrationBindings", bindings);
        ReflectionTestUtils.setField(handler, "motionSignalNormalizer",
            new Gb28181MotionSignalNormalizer(registrations, null, channels, validator, problems, clock));
        ReflectionTestUtils.setField(handler, "deviceSignalIngestPort", writer);
        var notifier = new VoglanderBusinessNotifierFallback();
        ReflectionTestUtils.setField(notifier, "dispatcher", new InboundEventDispatcher(List.of(handler)));
        var forwarder = new Gb28181EventForwarder(notifier, null, new GatewayProperties(), null);
        forwarder.onDeviceRegister(sender, null, session);
        assertNotNull(lookup.get());
        var resource = new org.springframework.core.io.ClassPathResource("protocol/device-event/v1/gb28181/alarm.xml");
        DeviceAlarmNotify xml;
        try (var input = resource.getInputStream()) {
            xml = (DeviceAlarmNotify)JAXBContext.newInstance(DeviceAlarmNotify.class).createUnmarshaller().unmarshal(input);
        }
        var receipt = new GbAlarmReceipt(receivedAt, session, channel, xml.getSn(), xml.getAlarmMethod(),
            xml.getInfo().getAlarmType(), xml.getAlarmTime(), xml.getAlarmPriority(), lookup.get().apply(channel));
        var first = openEvents(channel1OnlyToken);
        var denied = openEvents(noPermToken);
        forwarder.onAlarmNotify(channel, xml, receipt);
        forwarder.onAlarmNotify(channel, xml, receipt);
        assertBusinessRows(1);
        var initial = eventFrames(first);
        assertEquals(1, initial.size());
        assertTrue(eventFrames(denied).isEmpty());
        String eventId = JACKSON.readTree(initial.get(0).data()).required("eventId").asText();
        assertDeviceEventFrame(initial.get(0), "event.created", eventId, "1");

        var http = eventHttp(registrations, writer);
        var page = eventPage(http, channel1OnlyToken, 200);
        assertEquals(1L, page.at("/data/total").longValue());
        assertEquals(eventId, page.at("/data/items/0/eventId").textValue());
        var detail = eventDetail(http, channel1OnlyToken, eventId, 200).required("data");
        assertEquals("GB28181", detail.required("protocol").textValue());
        assertEquals("INSTANT", detail.required("eventMode").textValue());
        assertEquals(receivedAt.toEpochMilli(), detail.required("receivedTime").longValue());
        assertEquals(receivedAt.minusSeconds(3).toEpochMilli(), detail.required("occurredTime").longValue());
        assertTrue(detail.required("durationMs").isNull());
        assertTrue(detail.required("endedTime").isNull());

        var alarmPage = alarms.list(sender);
        assertEquals(2L, alarmPage.getLong("total"));
        long alarmId = alarmPage.getJSONArray("items").getJSONObject(0).getLongValue("id");
        alarms.acknowledge(alarmId);
        assertEquals(detail, eventDetail(http, channel1OnlyToken, eventId, 200).required("data"));
        var oldFrames = parseSseFrames(legacyStream.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(2L, oldFrames.stream().filter(frame -> "alarm.new".equals(frame.event())
            && frame.id() == null && frame.data().contains(sender)).count());

        var reconnected = openEvents(channel1OnlyToken);
        assertTrue(eventFrames(reconnected).isEmpty());
        assertEquals(detail, eventDetail(http, channel1OnlyToken, eventId, 200).required("data"));
        assertTrue(aclManager.revoke(grant));
        assertEquals(0L, eventPage(http, channel1OnlyToken, 200).at("/data/total").longValue());
        eventDetail(http, channel1OnlyToken, eventId, 404);
        xml.setSn("000075");
        var next = new GbAlarmReceipt(receivedAt.plusSeconds(1), session, channel, xml.getSn(), xml.getAlarmMethod(),
            xml.getInfo().getAlarmType(), xml.getAlarmTime(), xml.getAlarmPriority(), lookup.get().apply(channel));
        forwarder.onAlarmNotify(channel, xml, next);
        assertEquals(1, eventFrames(first).size());
        assertTrue(eventFrames(reconnected).isEmpty());
        assertTrue(eventFrames(denied).isEmpty());
        assertEquals(2L, eventPage(http, siteAdminToken, 200).at("/data/total").longValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_source_state", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tb_event_signal", Integer.class));
        assertEquals(3L, alarms.list(sender).getLong("total"));
        verify(publisher, org.mockito.Mockito.times(3)).pushAlarm(sender, null, null,
            xml.getAlarmPriority(), xml.getAlarmTime(), xml.getAlarmMethod());
        verify(legacy, org.mockito.Mockito.times(3)).add(any(AlarmDTO.class));
        bindings.close();
    }

    private MvcResult openEvents(String token) throws Exception {
        var result = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "event.created,event.updated")
                .param("token", token)
                .header("Accept", "text/event-stream")).andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return result;
    }

    private List<ParsedSseFrame> eventFrames(MvcResult result) throws Exception {
        return parseSseFrames(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).stream()
            .filter(frame -> frame.event() != null && frame.event().startsWith("event.")).toList();
    }

    private MockMvc eventHttp(EventSourceRegistry registrations, DeviceEventManager writer) {
        when(authService.hasActiveRolePermission(anyLong(), anyString())).thenAnswer(inv ->
            activeRolePermissions.getOrDefault((Long)inv.getArgument(0), Set.of()).contains((String)inv.getArgument(1)));
        return standaloneSetup(advised(new DeviceEventController(
            new DeviceEventQueryService(registrations, aclManager, writer), new DeviceEventWebAssembler())))
            .addInterceptors(new JwtAuthInterceptor(authService))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static JsonNode eventPage(MockMvc http, String token, int status) throws Exception {
        var response = http.perform(post("/api/v1/events/page").servletPath("/api/v1/events/page")
            .header("Authorization", "Bearer " + token).contentType("application/json").content("{}"))
            .andReturn().getResponse();
        assertEquals(status, response.getStatus());
        return JACKSON.readTree(response.getContentAsByteArray());
    }

    private static JsonNode eventDetail(MockMvc http, String token, String id, int status) throws Exception {
        var path = "/api/v1/events/" + id;
        var response = http.perform(get(path).servletPath(path)
            .header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        return JACKSON.readTree(response.getContentAsByteArray());
    }

    @Test
    void actualWriteRollsBackAllThreeTablesBeforeAnyFrameAndCanBeReplayed() {
        SseEmitter emitter = localBus.register(SseSubscriptionContext.authorized(
            "101", Set.of("event.created"), siteAdminSid, clock.instant().plus(Duration.ofHours(1))));
        SseEmitterTestCapture capture = new SseEmitterTestCapture();
        capture.attach(emitter);
        AtomicBoolean injected = new AtomicBoolean();
        DeviceEventStore failing = new DeviceEventStore(jdbc) {
            @Override
            public <T> T executeInNewWriteTransaction(Supplier<T> work) {
                return super.executeInNewWriteTransaction(() -> {
                    T result = work.get();
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void beforeCommit(boolean readOnly) {
                            if (injected.compareAndSet(false, true)) {
                                assertBusinessRows(1);
                                assertEquals("", capture.dump());
                                throw new IllegalStateException("before commit fault");
                            }
                        }
                    });
                    return result;
                });
            }
        };
        eventManager = publishingWriter(failing, sseBridge);
        Instant occurred = clock.instant().minusSeconds(4);
        assertEquals("before commit fault", assertThrows(IllegalStateException.class,
            () -> ingestGbSignal(gbChannel1Reg, "9202", occurred)).getMessage());
        assertTrue(injected.get());
        assertBusinessRows(0);
        assertEquals("", capture.dump());
        var retry = ingestGbSignal(gbChannel1Reg, "9202", occurred);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, retry.status());
        String first = capture.dump();
        assertTrue(first.contains(retry.eventId()));
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, ingestGbSignal(gbChannel1Reg, "9202", occurred).status());
        assertBusinessRows(1);
        assertEquals(first, capture.dump());
    }

    @Test
    void failedPublicationDoesNotRollbackAndReplayDoesNotSendAnotherFrame() {
        SseEventBus failingBus = mock(SseEventBus.class);
        doThrow(new RuntimeException("bus unavailable")).when(failingBus).publish(any(SseEvent.class));
        DeviceEventSseBridge bridge = new DeviceEventSseBridge(failingBus);
        eventManager = publishingWriter(eventStore, bridge);
        Instant occurred = clock.instant().minusSeconds(3);
        var result = ingestGbSignal(gbChannel1Reg, "9203", occurred);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, result.status());
        assertBusinessRows(1);
        assertEquals(1L, eventStore.findEventById(result.eventId()).orElseThrow().revision());
        var replay = ingestGbSignal(gbChannel1Reg, "9203", occurred);
        assertEquals(DeviceSignalIngestResult.Status.DUPLICATE, replay.status());
        assertEquals(result.eventId(), replay.eventId());
        verify(failingBus).publish(any(SseEvent.class));
        assertEquals(1L, bridge.publicationFailureCount());
    }

    @Test
    @DisplayName("E28: rolled-back transaction emits zero SSE frames and bridge failure never throws back")
    void rolledBackTransactionEmitsZeroFramesAndBridgeFailureIsIsolated() {
        SseEmitter emitter = localBus.register(SseSubscriptionContext.authorized(
            "101", Set.of("event.created"), siteAdminSid, clock.instant().plus(Duration.ofHours(1))));
        SseEmitterTestCapture capture = new SseEmitterTestCapture();
        capture.attach(emitter);

        // Simulate rollback inside DeviceEventStore transaction: throw before commit
        assertThrows(IllegalStateException.class, () -> eventStore.executeInNewWriteTransaction(() -> {
            assertTrue(TransactionSynchronizationManager.isSynchronizationActive());
            assertEquals(DeviceSignalIngestResult.Status.RETRYABLE_FAILURE,
                ingestGbSignal(gbChannel1Reg, "9201", clock.instant().minusSeconds(4)).status());
            throw new IllegalStateException("simulated rollback before commit");
        }));

        assertEquals("", capture.dump(), "Rolled-back transaction must emit zero SSE frames");

        // Bridge swallows downstream SseEventBus exception without propagating
        SseEventBus failingBus = mock(SseEventBus.class);
        doThrow(new RuntimeException("redis unavailable")).when(failingBus).publish(any(SseEvent.class));
        DeviceEventSseBridge resilientBridge = new DeviceEventSseBridge(failingBus);
        DeviceEventCommittedAppEvent committed = new DeviceEventCommittedAppEvent(
            "6f5a0e2b49d246a0b6ebf5f8899b3a11",
            DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE,
            1L,
            DeviceEventCommittedAppEvent.ChangeType.CREATED,
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            SITE_ID,
            gbChannel1Reg.registrationId(),
            gbChannel1Reg.channelRegistrationId()
        );
        assertDoesNotThrow(() -> resilientBridge.onCommitted(committed));
    }

    // =========================================================================
    // Upgrade 3: E13 per-frame ACL drop, E27 historical isolation, E28 session disconnect
    // =========================================================================

    @Test
    @DisplayName("E13 & E27: channel-only user receives ch1, drops device-level & ch2, respects mid-stream revoke & historical registration")
    void perFrameAclEnforcesChannelBoundaryMidStreamRevocationAndHistoricalRegistration() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "device,event.created,event.updated")
                .header("Authorization", "Bearer " + channel1OnlyToken)
                .header("Accept", "text/event-stream"))
            .andReturn();
        assertEquals(200, result.getResponse().getStatus());

        // 1. Channel-1 event -> ALLOWED
        DeviceSignalIngestResult ch1 = ingestGbSignal(gbChannel1Reg, "9301", clock.instant().minusSeconds(9));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, ch1.status(), ch1.reason());

        // 2. Device-level event (channel=null) -> DROPPED for channel-only user (E13)
        DeviceSignalIngestResult devOnly = ingestGbSignal(gbDeviceOnlyReg, "9302", clock.instant().minusSeconds(8));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, devOnly.status(), devOnly.reason());

        // 3. Channel-2 event -> DROPPED for channel-1-only user
        DeviceSignalIngestResult ch2 = ingestGbSignal(gbChannel2Reg, "9303", clock.instant().minusSeconds(7));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, ch2.status(), ch2.reason());

        // 4. Legacy device frame still flows (stream stayed open)
        localBus.publish(new SseEvent("device.online", Map.of("deviceId", DEVICE_ID)));

        String wire = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(wire.contains(ch1.eventId()), "Authorized channel-1 event must be delivered");
        assertFalse(wire.contains(devOnly.eventId()), "Device-level event must be dropped for channel-only user (E13)");
        assertFalse(wire.contains(ch2.eventId()), "Unauthorized channel-2 event must be dropped");
        assertTrue(wire.contains("event:device.online"), "Legacy frames must continue on open mixed stream");
        assertEquals(1, localBus.emitterCount());

        // 5. E13 mid-stream permission revocation (active session, remove Device:Device:Query) -> drops subsequent events
        activeRolePermissions.put(103L, Set.of());
        DeviceSignalIngestResult afterPermRevoke = ingestGbSignal(gbChannel1Reg, "9304",
            clock.instant().minusSeconds(6));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, afterPermRevoke.status(), afterPermRevoke.reason());
        assertFalse(result.getResponse().getContentAsString(StandardCharsets.UTF_8).contains(afterPermRevoke.eventId()),
            "Revoked permission must drop subsequent event frames immediately");
        assertEquals(1, localBus.emitterCount());

        // 6. E27 historical registration isolation: re-register channel with new endpoint -> new registration generation
        activeRolePermissions.put(103L, Set.of(DeviceEventQueryService.REQUIRED_PERMISSION));
        regManager.syncDeviceRegistration("GB28181", DEVICE_ID, "gb-ep-v2", ZoneOffset.UTC);
        ResolvedEventSource rotatedCh1 = regManager.syncChannelRegistration("GB28181", DEVICE_ID, CHANNEL_ID_1, "gb-ch1-v2");
        assertFalse(rotatedCh1.registrationId().equals(gbChannel1Reg.registrationId()));

        DeviceSignalIngestResult rotatedEvent = ingestGbSignal(rotatedCh1, "9305",
            clock.instant().minusSeconds(5));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, rotatedEvent.status(), rotatedEvent.reason());
        assertFalse(result.getResponse().getContentAsString(StandardCharsets.UTF_8).contains(rotatedEvent.eventId()),
            "Old registration ACL must not authorize events from rotated new registration (E27)");
    }

    @Test
    @DisplayName("E28: revoked or expired session actively completes and removes emitter on delivery and heartbeat (Local & Redis)")
    void revokedAndExpiredSessionDisconnectsEmitterOnDeliveryAndHeartbeatForBothBuses() {
        verifySessionDisconnectOnBus(true);
        verifySessionDisconnectOnBus(false);
    }

    private void verifySessionDisconnectOnBus(boolean useLocalBus) {
        SseEventBus bus = useLocalBus ? new LocalSseEventBus(authorizer) : newRedisBus(authorizer);
        Instant now = clock.instant();

        // 1. Revoked session disconnected on event delivery
        String revokedSid = "sid-revoke-" + useLocalBus;
        SseSubscriptionContext revokedCtx = SseSubscriptionContext.authorized(
            "101", Set.of("event.created"), revokedSid, now.plus(Duration.ofHours(1)));
        SseEmitter revokedEmitter = bus.register(revokedCtx);
        SseEmitterTestCapture revokedCapture = new SseEmitterTestCapture();
        revokedCapture.attach(revokedEmitter);

        // Legacy subscriber on same bus must NEVER be disconnected by event session checks
        SseSubscriptionContext legacyCtx = SseSubscriptionContext.authorized("101", Set.of("device"));
        SseEmitter legacyEmitter = bus.register(legacyCtx);
        SseEmitterTestCapture legacyCapture = new SseEmitterTestCapture();
        legacyCapture.attach(legacyEmitter);

        // Persist a real source row so SseDeliveryAuthorizer's DB-authoritative lookup is exercised
        DeviceSignalIngestResult seeded = ingestGbSignal(gbChannel1Reg,
            useLocalBus ? "9501" : "9502", now.minusSeconds(3));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, seeded.status(), seeded.reason());

        revokedSessions.add(revokedSid);
        SseEvent deviceEvent = new SseEvent(
            "event.created",
            seeded.eventId() + ":1",
            Map.of("eventId", seeded.eventId(), "eventType", "motion.detected", "revision", "1"),
            new SseEvent.EventAuthTarget(seeded.sourceId(), SITE_ID,
                gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId())
        );

        assertEquals(DeliveryDecision.DISCONNECT, authorizer.decide(revokedCtx, deviceEvent));
        bus.publishLocal(deviceEvent);

        assertTrue(revokedCapture.isCompleted(), "Revoked session emitter must be actively completed");
        assertEquals("", revokedCapture.dump(), "Revoked session must not receive the event frame");
        assertFalse(legacyCapture.isCompleted(), "Legacy connection must remain open");
        assertEquals(1, emitterCount(bus));

        // 2. Revoked session disconnected during heartbeat tick even with no events published
        String hbRevokedSid = "sid-hb-revoke-" + useLocalBus;
        SseEmitter hbRevokedEmitter = bus.register(SseSubscriptionContext.authorized(
            "101", Set.of("event.updated"), hbRevokedSid, now.plus(Duration.ofHours(1))));
        SseEmitterTestCapture hbRevokedCapture = new SseEmitterTestCapture();
        hbRevokedCapture.attach(hbRevokedEmitter);

        // 3. Expired session disconnected during heartbeat tick
        SseEmitter expiredEmitter = bus.register(SseSubscriptionContext.authorized(
            "101", Set.of("event.created"), siteAdminSid, now.minusSeconds(1)));
        SseEmitterTestCapture expiredCapture = new SseEmitterTestCapture();
        expiredCapture.attach(expiredEmitter);

        revokedSessions.add(hbRevokedSid);
        assertEquals(3, emitterCount(bus));

        triggerHeartbeat(bus);

        assertTrue(hbRevokedCapture.isCompleted(), "Heartbeat must complete revoked event-subscribed emitter");
        assertFalse(hbRevokedCapture.dump().contains("ping"), "Revoked emitter must be closed before sending ping");
        assertTrue(expiredCapture.isCompleted(), "Heartbeat must complete expired event-subscribed emitter");
        assertFalse(expiredCapture.dump().contains("ping"), "Expired emitter must be closed before sending ping");
        assertFalse(legacyCapture.isCompleted(), "Legacy emitter must remain open across heartbeat");
        assertTrue(legacyCapture.dump().contains("ping"), "Legacy emitter must still receive ping");
        assertEquals(1, emitterCount(bus));
    }

    @Test
    @DisplayName("P1-1: SseDeliveryAuthorizer fails closed when authTarget/sourceId/DB-source or deviceEventManager is missing")
    void authorizerFailsClosedOnMissingSourceIdOrUnknownSourceOrNullManager() {
        Instant now = clock.instant();
        SseSubscriptionContext adminCtx = SseSubscriptionContext.authorized(
            "101", Set.of("event.created"), siteAdminSid, now.plus(Duration.ofHours(1)));

        DeviceSignalIngestResult seeded = ingestGbSignal(gbChannel1Reg, "9601", now.minusSeconds(2));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, seeded.status(), seeded.reason());

        Map<String, String> payload = Map.of(
            "eventId", seeded.eventId(),
            "eventType", DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE,
            "revision", "1"
        );

        // Sanity check: real DB-backed sourceId -> ALLOW
        SseEvent validEvent = new SseEvent("event.created", seeded.eventId() + ":1", payload,
            new SseEvent.EventAuthTarget(seeded.sourceId(), SITE_ID,
                gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId()));
        assertEquals(DeliveryDecision.ALLOW, authorizer.decide(adminCtx, validEvent));

        // 1. authTarget == null -> DROP
        SseEvent nullTarget = new SseEvent("event.created", seeded.eventId() + ":1", payload, null);
        assertEquals(DeliveryDecision.DROP, authorizer.decide(adminCtx, nullTarget));

        // 2. authTarget.sourceId == null or blank (even with forged valid siteId & registrationId) -> DROP
        SseEvent nullSourceId = new SseEvent("event.created", seeded.eventId() + ":1", payload,
            new SseEvent.EventAuthTarget(null, SITE_ID,
                gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId()));
        assertEquals(DeliveryDecision.DROP, authorizer.decide(adminCtx, nullSourceId));

        SseEvent blankSourceId = new SseEvent("event.created", seeded.eventId() + ":1", payload,
            new SseEvent.EventAuthTarget("   ", SITE_ID,
                gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId()));
        assertEquals(DeliveryDecision.DROP, authorizer.decide(adminCtx, blankSourceId));

        // 3. authTarget.sourceId does not exist in tb_event_source_state -> DROP
        SseEvent missingDbSource = new SseEvent("event.created", seeded.eventId() + ":1", payload,
            new SseEvent.EventAuthTarget("ffffffffffffffffffffffffffffffff", SITE_ID,
                gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId()));
        assertEquals(DeliveryDecision.DROP, authorizer.decide(adminCtx, missingDbSource));

        // 4. deviceEventManager == null -> DROP even when sourceId + siteId + registrationId are populated
        SseDeliveryAuthorizer noManagerAuthorizer = new SseDeliveryAuthorizer(aclManager, clock);
        assertEquals(DeliveryDecision.DROP, noManagerAuthorizer.decide(adminCtx, validEvent));
    }

    @Test
    @DisplayName("P1-2: authorizer RuntimeException on emitter #1 is isolated and never starves emitter #2 or Redis broadcast")
    void authorizerExceptionIsIsolatedPerEmitterOnDeliveryAndHeartbeatForBothBuses() {
        verifyAuthorizerExceptionIsolation(true);
        verifyAuthorizerExceptionIsolation(false);
    }

    private void verifyAuthorizerExceptionIsolation(boolean useLocalBus) {
        SseDeliveryAuthorizer flakyAuthorizer = mock(SseDeliveryAuthorizer.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        SseDomainMetrics metrics = new SseDomainMetrics(meterRegistry);

        SseEventBus bus;
        StringRedisTemplate redisTemplate = null;
        if (useLocalBus) {
            bus = new LocalSseEventBus(flakyAuthorizer, metrics);
        } else {
            RedisBackedSseEventBus redisBus = new RedisBackedSseEventBus(flakyAuthorizer, metrics);
            redisTemplate = mock(StringRedisTemplate.class);
            ReflectionTestUtils.setField(redisBus, "stringRedisTemplate", redisTemplate);
            bus = redisBus;
        }

        SseSubscriptionContext failingCtx = SseSubscriptionContext.authorized("101", Set.of("event.created"));
        SseSubscriptionContext healthyCtx = SseSubscriptionContext.authorized("102", Set.of("event.created"));
        SseEmitter failingEmitter = bus.register(failingCtx);
        SseEmitter healthyEmitter = bus.register(healthyCtx);
        SseEmitterTestCapture failingCapture = new SseEmitterTestCapture();
        SseEmitterTestCapture healthyCapture = new SseEmitterTestCapture();
        failingCapture.attach(failingEmitter);
        healthyCapture.attach(healthyEmitter);

        when(flakyAuthorizer.decide(eq(failingCtx), any(SseEvent.class)))
            .thenThrow(new RuntimeException("transient DB hiccup"));
        when(flakyAuthorizer.decide(eq(healthyCtx), any(SseEvent.class)))
            .thenReturn(DeliveryDecision.ALLOW);
        when(flakyAuthorizer.shouldDisconnectOnHeartbeat(eq(failingCtx)))
            .thenThrow(new RuntimeException("transient session lookup failure"));
        when(flakyAuthorizer.shouldDisconnectOnHeartbeat(eq(healthyCtx)))
            .thenReturn(false);

        SseEvent event = new SseEvent("event.created", "6f5a0e2b49d246a0b6ebf5f8899b3a11:1",
            Map.of("eventId", "6f5a0e2b49d246a0b6ebf5f8899b3a11", "eventType", "motion.detected", "revision", "1"),
            null);

        assertDoesNotThrow(() -> bus.publish(event));

        assertEquals("", failingCapture.dump(), "Failing emitter must fail closed (drop frame)");
        assertFalse(failingCapture.isCompleted(), "Transient authorizer error must not spuriously disconnect emitter");
        assertTrue(healthyCapture.dump().contains("6f5a0e2b49d246a0b6ebf5f8899b3a11"),
            "Healthy emitter #2 must still receive delivery when emitter #1 throws");
        assertEquals(1.0, meterRegistry.get("sse_delivery_filtered_total")
            .tag("bus_type", useLocalBus ? "LOCAL" : "REDIS").counter().count());
        if (redisTemplate != null) {
            verify(redisTemplate).convertAndSend(eq("sse:broadcast"), anyString());
        }

        assertDoesNotThrow(() -> triggerHeartbeat(bus));
        assertFalse(failingCapture.isCompleted(), "Heartbeat authorizer exception must not spuriously disconnect emitter #1");
        assertTrue(healthyCapture.dump().contains("ping"), "Healthy emitter #2 must still receive heartbeat ping");
        assertEquals(2, emitterCount(bus));
    }

    @Test
    @DisplayName("P2-1: non-event topics structurally omit SSE id: line even if SseEvent.id is populated")
    void nonEventTopicsNeverEmitSseIdLineEvenWhenEventIdFieldIsSet() {
        for (boolean useLocal : new boolean[] {true, false}) {
            SseEventBus bus = useLocal ? new LocalSseEventBus(authorizer) : newRedisBus(authorizer);
            SseEmitter emitter = bus.register(SseSubscriptionContext.authorized("101", Set.of("device")));
            SseEmitterTestCapture capture = new SseEmitterTestCapture();
            capture.attach(emitter);

            SseEvent legacyWithId = new SseEvent("device.online", Map.of("deviceId", DEVICE_ID));
            legacyWithId.setId("should-never-appear:1");
            bus.publishLocal(legacyWithId);

            String delivered = capture.dump();
            assertTrue(delivered.contains("event:device.online"), delivered);
            assertTrue(delivered.contains(DEVICE_ID), delivered);
            assertFalse(delivered.contains("id:"), "Non-event topics must NEVER emit id: line; actual=" + delivered);
        }
    }

    @Test
    @DisplayName("P2-2: topics edge cases, non-JWT event disconnect, and Last-Event-ID sanitization")
    void edgeCasesForTopicsNonJwtEventDisconnectAndLastEventIdSanitization() throws Exception {
        // 1. "event," -> rejected 403 / 403 JSON
        MvcResult trailingComma = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "event,")
                .header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", "text/event-stream"))
            .andReturn();
        assertEquals(403, trailingComma.getResponse().getStatus());
        assertEquals("application/json;charset=UTF-8", trailingComma.getResponse().getContentType());
        assertEquals(403, JACKSON.readTree(trailingComma.getResponse().getContentAsByteArray()).required("code").asInt());

        // 2. "event.created " (trailing space) -> accepted 200 and receives event.created
        MvcResult trimmedEvent = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "event.created ")
                .header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", "text/event-stream"))
            .andReturn();
        assertEquals(200, trimmedEvent.getResponse().getStatus());

        // 3. "EVENT" (uppercase) -> accepted 200, NEVER receives event.created / event.updated
        MvcResult uppercaseEvent = mvc.perform(get("/api/v1/stream/events")
                .param("topics", "EVENT")
                .header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", "text/event-stream"))
            .andReturn();
        assertEquals(200, uppercaseEvent.getResponse().getStatus());

        DeviceSignalIngestResult created = ingestGbSignal(gbChannel1Reg, "9701", clock.instant().minusSeconds(3));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, created.status(), created.reason());
        assertTrue(trimmedEvent.getResponse().getContentAsString(StandardCharsets.UTF_8).contains(created.eventId()),
            "Trimmed 'event.created ' must receive committed event.created");
        assertEquals("", uppercaseEvent.getResponse().getContentAsString(StandardCharsets.UTF_8),
            "Uppercase 'EVENT' must never receive event.created or event.updated");

        // 4. Non-JWT token (sessionId == null / expiresAt == null) subscribing to event.created -> fail-closed DISCONNECT
        //    on delivery & heartbeat, while non-JWT legacy 'device' subscription stays open
        LocalSseEventBus isolatedBus = new LocalSseEventBus(authorizer);
        SseSubscriptionContext nonJwtEventDeliveryCtx = SseSubscriptionContext.authorized("101", Set.of("event.created"));
        SseEmitter nonJwtEventDeliveryEmitter = isolatedBus.register(nonJwtEventDeliveryCtx);
        SseEmitterTestCapture nonJwtEventDeliveryCapture = new SseEmitterTestCapture();
        nonJwtEventDeliveryCapture.attach(nonJwtEventDeliveryEmitter);

        SseSubscriptionContext nonJwtEventHbCtx = SseSubscriptionContext.authorized("101", Set.of("event.updated"));
        SseEmitter nonJwtEventHbEmitter = isolatedBus.register(nonJwtEventHbCtx);
        SseEmitterTestCapture nonJwtEventHbCapture = new SseEmitterTestCapture();
        nonJwtEventHbCapture.attach(nonJwtEventHbEmitter);

        SseSubscriptionContext nonJwtLegacyCtx = SseSubscriptionContext.authorized("101", Set.of("device"));
        SseEmitter nonJwtLegacyEmitter = isolatedBus.register(nonJwtLegacyCtx);
        SseEmitterTestCapture nonJwtLegacyCapture = new SseEmitterTestCapture();
        nonJwtLegacyCapture.attach(nonJwtLegacyEmitter);

        SseEvent createdSse = new SseEvent("event.created", created.eventId() + ":1",
            Map.of("eventId", created.eventId(), "eventType", "motion.detected", "revision", "1"),
            new SseEvent.EventAuthTarget(created.sourceId(), SITE_ID,
                gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId()));
        isolatedBus.publishLocal(createdSse);
        assertTrue(nonJwtEventDeliveryCapture.isCompleted(), "Non-JWT event.created subscriber must DISCONNECT on delivery");
        assertEquals("", nonJwtEventDeliveryCapture.dump());
        assertFalse(nonJwtLegacyCapture.isCompleted());

        isolatedBus.heartbeat();
        assertTrue(nonJwtEventHbCapture.isCompleted(), "Non-JWT event.updated subscriber must DISCONNECT on heartbeat");
        assertFalse(nonJwtEventHbCapture.dump().contains("ping"));
        assertFalse(nonJwtLegacyCapture.isCompleted(), "Non-JWT legacy device subscriber must remain open on heartbeat");
        assertTrue(nonJwtLegacyCapture.dump().contains("ping"));
        assertEquals(1, isolatedBus.emitterCount());

        // 5. Last-Event-ID containing CR/LF control chars and length > 128 -> control chars stripped and capped at 128
        String maliciousHeader = "abc\r\nforged-log-line\t" + "x".repeat(200);
        String sanitized = ReflectionTestUtils.invokeMethod(SseController.class, "sanitizeLastEventId", maliciousHeader);
        assertNotNull(sanitized);
        assertEquals(128, sanitized.length());
        assertFalse(sanitized.contains("\r"));
        assertFalse(sanitized.contains("\n"));
        assertFalse(sanitized.contains("\t"));
        assertTrue(sanitized.startsWith("abcforged-log-linex"));
    }

    // =========================================================================
    // Upgrade 2 & 3: RedisBackedSseEventBus cross-node JSON envelope & backward compat
    // =========================================================================

    @Test
    @DisplayName("Redis envelope preserves id and authTarget across nodes without leaking internal fields into wire data")
    void redisEnvelopePreservesIdAndAuthTargetAndStaysBackwardCompatible() throws Exception {
        RedisBackedSseEventBus publisherNode = newRedisBus(authorizer);
        StringRedisTemplate redisTemplate = (StringRedisTemplate) ReflectionTestUtils.getField(publisherNode, "stringRedisTemplate");

        // Subscribe on a separate receiving node (different nodeId)
        RedisBackedSseEventBus receiverNode = newRedisBus(authorizer);
        SseEmitter allowedEmitter = receiverNode.register(SseSubscriptionContext.authorized(
            "103", Set.of("event.created"), channel1OnlySid, clock.instant().plus(Duration.ofHours(1))));
        SseEmitterTestCapture allowedCapture = new SseEmitterTestCapture();
        allowedCapture.attach(allowedEmitter);

        SseEmitter legacyEmitter = receiverNode.register(SseSubscriptionContext.authorized(
            "102", Set.of("device")));
        SseEmitterTestCapture legacyCapture = new SseEmitterTestCapture();
        legacyCapture.attach(legacyEmitter);

        // Publish via DeviceEventSseBridge on node A using a real DB-ingested source so receiver re-reads tb_event_source_state
        DeviceEventSseBridge nodeABridge = new DeviceEventSseBridge(publisherNode);
        DeviceSignalIngestResult ingested = ingestGbSignal(gbChannel1Reg, "9401", clock.instant().minusSeconds(3));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, ingested.status(), ingested.reason());
        DeviceEventCommittedAppEvent dbCommitted = new DeviceEventCommittedAppEvent(
            ingested.eventId(),
            DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE,
            1L,
            DeviceEventCommittedAppEvent.ChangeType.CREATED,
            ingested.sourceId(),
            SITE_ID,
            gbChannel1Reg.registrationId(),
            gbChannel1Reg.channelRegistrationId()
        );
        nodeABridge.onCommitted(dbCommitted);

        ArgumentCaptor<String> envelopeCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq("sse:broadcast"), envelopeCaptor.capture());
        String rawEnvelope = envelopeCaptor.getValue();

        // Envelope preserves id and authTarget, never carries subscription fields
        JsonNode envelopeJson = JACKSON.readTree(rawEnvelope);
        assertEquals("event.created", envelopeJson.required("topic").asText());
        assertEquals(ingested.eventId() + ":1", envelopeJson.required("id").asText());
        assertEquals(ingested.sourceId(), envelopeJson.required("authTarget").required("sourceId").asText());
        assertFalse(envelopeJson.has("emitterId"));
        assertFalse(envelopeJson.has("userId"));

        // Receiving node decodes JSON envelope and dispatches locally
        SseEvent decoded = JSON.parseObject(rawEnvelope, SseEvent.class);
        ReflectionTestUtils.invokeMethod(receiverNode, "handleRemote", decoded);

        String delivered = allowedCapture.dump();
        assertTrue(delivered.contains("event:event.created"), delivered);
        assertTrue(delivered.contains("id:" + ingested.eventId() + ":1"), delivered);
        assertTrue(delivered.contains("\"eventId\":\"" + ingested.eventId() + "\""), delivered);
        assertTrue(delivered.contains("\"eventType\":\"motion.detected\""), delivered);
        assertTrue(delivered.contains("\"revision\":\"1\""), delivered);
        // Internal ACL fields must NEVER leak into client wire data
        assertFalse(delivered.contains("authTarget"), delivered);
        assertFalse(delivered.contains("registrationId"), delivered);
        assertFalse(delivered.contains("sourceId"), delivered);
        assertFalse(delivered.contains(SITE_ID), delivered);

        // Backward compatibility: legacy 2-field {topic, data} JSON from older node delivers without id:
        String legacyJson = "{\"topic\":\"device.online\",\"data\":{\"deviceId\":\"dev-legacy-1\"}}";
        SseEvent legacyDecoded = JSON.parseObject(legacyJson, SseEvent.class);
        ReflectionTestUtils.invokeMethod(receiverNode, "handleRemote", legacyDecoded);
        String legacyDelivered = legacyCapture.dump();
        assertTrue(legacyDelivered.contains("event:device.online"), legacyDelivered);
        assertTrue(legacyDelivered.contains("dev-legacy-1"), legacyDelivered);
        assertFalse(legacyDelivered.contains("id:"), "Legacy 2-field message must omit id: line");
    }

    @Test
    void channelDenyCannotDisappearBetweenUserAndRoleReads() throws Exception {
        verifyContinuousDenial(DenyTransfer.ROLE_TO_USER);
    }

    @Test
    void channelDenyCannotDisappearBetweenRoleBatches() throws Exception {
        verifyContinuousDenial(DenyTransfer.LAST_TO_FIRST_ROLE);
    }

    @Test
    void functionalGrantCannotCombineWithALaterResourceGrant() throws Exception {
        verifyContinuousDenial(DenyTransfer.REVOKE_FUNCTION_FIRST);
    }

    private void verifyContinuousDenial(DenyTransfer transfer) throws Exception {
        var visible = ingestGbSignal(gbChannel1Reg, "9520", clock.instant().minusSeconds(3));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, visible.status(), visible.reason());
        var publisher = newRedisBus(authorizer);
        var transport = (StringRedisTemplate) ReflectionTestUtils.getField(publisher, "stringRedisTemplate");
        eventManager = publishingWriter(eventStore, new DeviceEventSseBridge(publisher));
        var hidden = ingestGbSignal(gbChannel2Reg, "9521", clock.instant().minusSeconds(2));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, hidden.status(), hidden.reason());
        var wire = ArgumentCaptor.forClass(String.class);
        verify(transport).convertAndSend(eq("sse:broadcast"), wire.capture());
        SseEvent delayed = ReflectionTestUtils.invokeMethod(RedisBackedSseEventBus.class, "decodeEnvelope", wire.getValue());
        assertNotNull(delayed);

        var race = new InterleavedAclReads(transfer);
        aclManager = race.reader();
        var http = eventHttp(registry, eventManager);
        var receiver = newRedisBus(new SseDeliveryAuthorizer(aclManager, eventManager, clock));
        var capture = new SseEmitterTestCapture();
        capture.attach(receiver.register(SseSubscriptionContext.authorized(
            "103", Set.of("event.created"), channel1OnlySid, clock.instant().plusSeconds(300))));
        ReflectionTestUtils.invokeMethod(receiver, "handleRemote", delayed);
        var page = eventPage(http, channel1OnlyToken, 200);
        assertAll(
            () -> assertEquals("", capture.dump(), "remote frame"),
            () -> assertEquals(1, page.required("data").required("total").intValue(), "authorized total"),
            () -> assertEquals(1, page.required("data").required("items").size(), "authorized rows"),
            () -> assertEquals(visible.eventId(), page.at("/data/items/0/eventId").textValue()),
            () -> assertEquals(404, eventDetail(http, channel1OnlyToken, hidden.eventId(), 404).required("code").intValue()),
            () -> assertEquals(5, race.completed, "one frame plus both checks of page and detail"),
            () -> assertEquals(Connection.TRANSACTION_REPEATABLE_READ, race.isolation));

        // Remove the last restriction for real. A new decision on the same open session must see it.
        race.allow();
        ReflectionTestUtils.invokeMethod(receiver, "handleRemote", delayed);
        assertTrue(capture.dump().contains("id:" + hidden.eventId() + ":1"));
        assertEquals(2, eventPage(http, channel1OnlyToken, 200).at("/data/total").intValue());
        assertEquals(hidden.eventId(), eventDetail(http, channel1OnlyToken, hidden.eventId(), 200).at("/data/eventId").textValue());
    }

    private enum DenyTransfer { ROLE_TO_USER, LAST_TO_FIRST_ROLE, REVOKE_FUNCTION_FIRST }

    // The reader and the committing writer have distinct DataSource identities on the same temporary WAL file.
    // Each handoff adds the new restriction first, then restores the original in the same safe order.
    private final class InterleavedAclReads extends JdbcTemplate {
        private final EventResourceAclManager writer = aclManager;
        private final DenyTransfer transfer;
        private final long lastRole;
        private String deny;
        private String replacement;
        private int completed;
        private Integer isolation;

        InterleavedAclReads(DenyTransfer transfer) {
            super(new DriverManagerDataSource(((DriverManagerDataSource) jdbc.getDataSource()).getUrl()));
            this.transfer = transfer;
            jdbc.execute("PRAGMA journal_mode=WAL");
            jdbc.update("INSERT INTO tb_role(id,role_name,status) VALUES(13,'event-reader',1)");
            jdbc.update("INSERT INTO tb_user_role(user_id,role_id) VALUES(103,13)");
            jdbc.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(13,503)");
            lastRole = transfer == DenyTransfer.LAST_TO_FIRST_ROLE ? 1013L : 13L;
            List<RoleDTO> roles = new ArrayList<>();
            for (long id = 13L; id <= lastRole; id++) {
                roles.add(role(id, 1));
            }
            users.get(103L).setRoles(roles);
            writer.grant(PrincipalType.ROLE, 13L, SITE_ID, ScopeType.DEVICE, gbChannel2Reg.registrationId(), null, Effect.ALLOW);
            deny = denyChannel(PrincipalType.ROLE, lastRole);
        }

        EventResourceAclManager reader() {
            var cfg = new MybatisConfiguration(new Environment("acl", new SpringManagedTransactionFactory(), getDataSource()));
            cfg.addMapper(UserRoleMapper.class);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
            var permissions = new UserManager();
            ReflectionTestUtils.setField(permissions, "userRoleMapper", session.getMapper(UserRoleMapper.class));
            var sessions = mock(UserService.class);
            when(sessions.getUserBySession(103L, channel1OnlySid)).thenReturn(users.get(103L));
            var target = new EventResourceAclManager(new EventResourceAclStore(this), sessions, permissions, clock);
            var advice = new TransactionInterceptor();
            advice.setTransactionManager(new DataSourceTransactionManager(getDataSource()));
            advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
            var proxy = new ProxyFactory(target);
            proxy.setProxyTargetClass(true);
            proxy.addAdvice(advice);
            return (EventResourceAclManager) proxy.getProxy();
        }

        private String denyChannel(PrincipalType type, long id) {
            return writer.grant(type, id, SITE_ID, ScopeType.CHANNEL, gbChannel2Reg.registrationId(),
                gbChannel2Reg.channelRegistrationId(), Effect.DENY);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (deny == null) {
                return super.query(sql, mapper, args);
            }
            boolean user = sql.contains("principal_type = 'USER'");
            if (user && transfer == DenyTransfer.REVOKE_FUNCTION_FIRST) {
                assertEquals(1, jdbc.update("DELETE FROM tb_role_menu WHERE role_id=13 AND menu_id=503"));
                assertTrue(writer.revoke(deny));
            }
            List<T> rows = super.query(sql, mapper, args);
            if (user && transfer == DenyTransfer.ROLE_TO_USER) {
                replacement = denyChannel(PrincipalType.USER, 103L);
                assertTrue(writer.revoke(deny));
            }
            if (sql.contains("principal_type = 'ROLE'")) {
                assertTrue(args.length <= 104, "at most 100 role parameters plus site and historical target");
                if (transfer == DenyTransfer.LAST_TO_FIRST_ROLE && args[1].equals(13L)) {
                    replacement = denyChannel(PrincipalType.ROLE, 13L);
                    assertTrue(writer.revoke(deny));
                }
                if (List.of(args).contains(lastRole)) {
                    deny = denyChannel(PrincipalType.ROLE, lastRole);
                    if (transfer == DenyTransfer.REVOKE_FUNCTION_FIRST) {
                        assertEquals(1, jdbc.update("INSERT INTO tb_role_menu(role_id,menu_id) VALUES(13,503)"));
                    } else {
                        assertTrue(writer.revoke(replacement));
                    }
                    isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
                    completed++;
                }
            }
            return rows;
        }

        void allow() {
            assertTrue(writer.revoke(deny));
            deny = null;
        }
    }

    @Test
    void droppedRedisFrameIsReadableAndDelayedDeliveryUsesCurrentChannelPermissions() throws Exception {
        var publisher = newRedisBus(authorizer);
        var transport = (StringRedisTemplate) ReflectionTestUtils.getField(publisher, "stringRedisTemplate");
        var receiver = newRedisBus(authorizer);
        var scoped = new SseEmitterTestCapture();
        var admin = new SseEmitterTestCapture();
        Instant expires = clock.instant().plus(Duration.ofHours(1));
        scoped.attach(receiver.register(SseSubscriptionContext.authorized(
            "103", Set.of("event.created"), channel1OnlySid, expires)));
        admin.attach(receiver.register(SseSubscriptionContext.authorized(
            "101", Set.of("event.created"), siteAdminSid, expires)));
        var grant = aclManager.grant(PrincipalType.ROLE, 13L, SITE_ID, ScopeType.CHANNEL,
            gbChannel2Reg.registrationId(), gbChannel2Reg.channelRegistrationId(), Effect.ALLOW);
        eventManager = publishingWriter(eventStore, new DeviceEventSseBridge(publisher));
        var http = eventHttp(registry, eventManager);

        // Leave a real post-commit publication undelivered. Both read paths must converge without the frame.
        var first = ingestGbSignal(gbChannel2Reg, "9510", clock.instant().minusSeconds(4));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, first.status(), first.reason());
        var wire = ArgumentCaptor.forClass(String.class);
        verify(transport).convertAndSend(eq("sse:broadcast"), wire.capture());
        var raw = wire.getValue();
        assertEquals("", scoped.dump());
        assertEquals("", admin.dump());
        var readback = eventDetail(http, channel1OnlyToken, first.eventId(), 200).required("data");
        var page = eventPage(http, channel1OnlyToken, 200);
        assertEquals(1, page.at("/data/total").intValue());
        assertEquals(readback, page.at("/data/items/0"));
        assertEquals("1", readback.required("revision").textValue());

        // Decode exactly what the other node published, but only after revocation.
        assertTrue(aclManager.revoke(grant));
        SseEvent delayed = ReflectionTestUtils.invokeMethod(RedisBackedSseEventBus.class, "decodeEnvelope", raw);
        assertNotNull(delayed);
        ReflectionTestUtils.invokeMethod(receiver, "handleRemote", delayed);
        assertTrue(admin.dump().contains("id:" + first.eventId() + ":1"));
        assertEquals("", scoped.dump());
        assertEquals(0, eventPage(http, channel1OnlyToken, 200).at("/data/total").intValue());
        assertEquals(404, eventDetail(http, channel1OnlyToken, first.eventId(), 404).required("code").intValue());
        assertEquals(readback, eventDetail(http, siteAdminToken, first.eventId(), 200).required("data"));

        // The same open session must still receive an event for its other authorized channel.
        var allowed = ingestGbSignal(gbChannel1Reg, "9511", clock.instant().minusSeconds(3));
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, allowed.status(), allowed.reason());
        var all = ArgumentCaptor.forClass(String.class);
        verify(transport, org.mockito.Mockito.times(2)).convertAndSend(eq("sse:broadcast"), all.capture());
        SseEvent next = ReflectionTestUtils.invokeMethod(RedisBackedSseEventBus.class, "decodeEnvelope", all.getValue());
        ReflectionTestUtils.invokeMethod(receiver, "handleRemote", next);
        assertTrue(scoped.dump().contains("id:" + allowed.eventId() + ":1"));
        assertFalse(scoped.dump().contains(first.eventId()));
        assertEquals(2, emitterCount(receiver));
        assertEquals(allowed.eventId(), eventPage(http, channel1OnlyToken, 200).at("/data/items/0/eventId").textValue());
        assertEquals(2, eventPage(http, siteAdminToken, 200).at("/data/total").intValue());
    }

    // =========================================================================
    // Upgrade 5: E30 Multi-Node SSE Deployment Guard
    // =========================================================================

    @Test
    @DisplayName("E30: DeviceEventSseDeploymentGuard blocks multi-node+local/null-bus and permits single-node+local and multi-node+redis")
    void deploymentGuardEnforcesMultiNodeRedisRequirement() throws Exception {
        // 1. Single-node + local -> allowed
        DeviceEventSseDeploymentGuard singleLocal = new DeviceEventSseDeploymentGuard(
            "single-node", "local", true, localBus);
        assertDoesNotThrow(singleLocal::verifyStartupConfiguration);
        assertTrue(singleLocal.isEventSsePermitted());

        // 2. Multi-node + redis + RedisBackedSseEventBus -> allowed
        RedisBackedSseEventBus redisBus = newRedisBus(authorizer);
        DeviceEventSseDeploymentGuard multiRedis = new DeviceEventSseDeploymentGuard(
            "multi-node", "redis", true, redisBus);
        assertDoesNotThrow(multiRedis::verifyStartupConfiguration);
        assertTrue(multiRedis.isEventSsePermitted());

        // 3. Multi-node + local + enabled -> BLOCKED (fail-fast IllegalStateException)
        DeviceEventSseDeploymentGuard multiLocal = new DeviceEventSseDeploymentGuard(
            "multi-node", "local", true, localBus);
        IllegalStateException ex = assertThrows(IllegalStateException.class, multiLocal::afterPropertiesSet);
        assertTrue(ex.getMessage().contains("sse.type=redis"));
        assertFalse(multiLocal.isEventSsePermitted());

        // 4. Multi-node + sse.type=redis but LocalSseEventBus active -> BLOCKED
        DeviceEventSseDeploymentGuard mismatchedBus = new DeviceEventSseDeploymentGuard(
            "multi-node", "redis", true, localBus);
        assertThrows(IllegalStateException.class, mismatchedBus::afterPropertiesSet);
        assertFalse(mismatchedBus.isEventSsePermitted());

        // 4b. P1-3: Multi-node + sse.type=redis but SseEventBus == null (e.g. RedisConnectionFactory absent) -> BLOCKED
        DeviceEventSseDeploymentGuard nullBusMultiNode = new DeviceEventSseDeploymentGuard(
            "multi-node", "redis", true, null);
        assertThrows(IllegalStateException.class, nullBusMultiNode::afterPropertiesSet);
        assertFalse(nullBusMultiNode.isEventSsePermitted());

        // 5. Invalid deployment mode -> BLOCKED
        DeviceEventSseDeploymentGuard invalidMode = new DeviceEventSseDeploymentGuard(
            "cluster-unknown", "redis", true, redisBus);
        assertThrows(IllegalStateException.class, invalidMode::afterPropertiesSet);

        // 6. Multi-node + local + event SSE explicitly disabled -> startup succeeds, event SSE refused while legacy works
        DeviceEventSseDeploymentGuard multiDisabled = new DeviceEventSseDeploymentGuard(
            "multi-node", "local", false, localBus);
        assertDoesNotThrow(multiDisabled::afterPropertiesSet);
        assertFalse(multiDisabled.isEventSsePermitted());

        SseEventBus mockBus = mock(SseEventBus.class);
        when(mockBus.register(any(SseSubscriptionContext.class))).thenReturn(new SseEmitter());
        DeviceEventSseBridge disabledBridge = new DeviceEventSseBridge(mockBus, multiDisabled);
        disabledBridge.onCommitted(new DeviceEventCommittedAppEvent(
            "6f5a0e2b49d246a0b6ebf5f8899b3a11", "motion.detected", 1L,
            DeviceEventCommittedAppEvent.ChangeType.CREATED,
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", SITE_ID,
            gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId()));
        verifyNoInteractions(mockBus);

        MockMvc disabledMvc = standaloneSetup(advised(
            new SseController(mockBus, new AuthenticatedUserResolver(authService), multiDisabled)))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
        MvcResult rejectedEventSse = disabledMvc.perform(get("/api/v1/stream/events")
                .param("topics", "event.created")
                .header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", "text/event-stream"))
            .andReturn();
        assertEquals(503, rejectedEventSse.getResponse().getStatus());
        assertEquals("application/json;charset=UTF-8", rejectedEventSse.getResponse().getContentType());
        verify(mockBus, never()).register(any());

        MvcResult allowedLegacy = disabledMvc.perform(get("/api/v1/stream/events")
                .param("topics", "device,live,alarm")
                .header("Authorization", "Bearer " + siteAdminToken))
            .andReturn();
        assertEquals(200, allowedLegacy.getResponse().getStatus());
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static String formatUtc30(Instant instant) {
        return new DeviceEventClockValidator().formatUtc30(instant);
    }

    private DeviceSignalIngestResult ingestGbSignal(ResolvedEventSource reg, String sn, Instant occurredAt) {
        DeviceSignal signal = DeviceSignal.builder()
            .siteId(SITE_ID)
            .protocol(DeviceEventProtocolEnum.GB28181)
            .deviceId(reg.deviceId())
            .channelId(reg.channelId())
            .registrationId(reg.registrationId())
            .channelRegistrationId(reg.channelRegistrationId())
            .authVersion(reg.authVersion())
            .deviceName("门口摄像机")
            .channelName(reg.channelId() != null ? "主码流" : null)
            .eventType(DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE)
            .originalType(GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER)
            .dedupStrategy(DeviceEventDedupStrategyEnum.GB1)
            .topicNamespaceUri("Notify.Alarm")
            .topicLocalPath("")
            .gbPacketDeviceId(reg.channelId() != null ? reg.channelId() : reg.deviceId())
            .gbSn(sn)
            .gbAlarmMethod("5")
            .gbAlarmType("2")
            .rawOccurredAt(formatUtc30(occurredAt))
            .receivedAt(formatUtc30(clock.instant()))
            .captureEpoch(1L)
            .diagnosticAttributes(List.of(new NameValuePair("AlarmMethod", "5"), new NameValuePair("AlarmType", "2")))
            .build();
        return eventManager.ingest(signal);
    }

    private DeviceSignalIngestResult ingestOnvifSignal(DeviceSignalTypeEnum signalType, boolean active,
                                                       Instant occurredAt, String sequence) {
        DeviceSignal signal = DeviceSignal.builder()
            .siteId(SITE_ID)
            .protocol(DeviceEventProtocolEnum.ONVIF)
            .deviceId(onvifChannel1Reg.deviceId())
            .channelId(onvifChannel1Reg.channelId())
            .registrationId(onvifChannel1Reg.registrationId())
            .channelRegistrationId(onvifChannel1Reg.channelRegistrationId())
            .authVersion(onvifChannel1Reg.authVersion())
            .deviceName("门口摄像机")
            .channelName("主码流")
            .eventType(DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE)
            .originalType(ONVIF_ORIGINAL_TYPE)
            .signalType(signalType)
            .active(active)
            .dedupStrategy(DeviceEventDedupStrategyEnum.ON1_SEQ)
            .topicNamespaceUri(ONVIF_TOPIC_URI)
            .topicLocalPath(ONVIF_TOPIC_PATH)
            .stableSources(LOCKED_SOURCES)
            .stableKeys(List.of())
            .propertyName("IsMotion")
            .propertyOperation("Changed")
            .sourceSequence(sequence)
            .sequenceScope("seq-scope-1")
            .subscriptionEpoch("sub-epoch-1")
            .rawOccurredAt(formatUtc30(occurredAt))
            .receivedAt(formatUtc30(clock.instant()))
            .captureEpoch(1L)
            .diagnosticAttributes(List.of(new NameValuePair("PropertyOperation", "Changed")))
            .build();
        return eventManager.ingest(signal);
    }

    private static RedisBackedSseEventBus newRedisBus(SseDeliveryAuthorizer auth) {
        RedisBackedSseEventBus bus = new RedisBackedSseEventBus(auth);
        ReflectionTestUtils.setField(bus, "stringRedisTemplate", mock(StringRedisTemplate.class));
        return bus;
    }

    private static int emitterCount(SseEventBus bus) {
        return bus instanceof LocalSseEventBus local
            ? local.emitterCount()
            : ((RedisBackedSseEventBus) bus).emitterCount();
    }

    private static void triggerHeartbeat(SseEventBus bus) {
        if (bus instanceof LocalSseEventBus local) {
            local.heartbeat();
        } else {
            ((RedisBackedSseEventBus) bus).heartbeat();
        }
    }

    private record ParsedSseFrame(String event, String id, String data) {}

    private static List<ParsedSseFrame> parseSseFrames(String rawStream) {
        List<ParsedSseFrame> frames = new ArrayList<>();
        String normalized = rawStream.replace("\r\n", "\n");
        for (String block : normalized.split("\n\n")) {
            if (block.isBlank()) {
                continue;
            }
            String event = null;
            String id = null;
            StringBuilder data = new StringBuilder();
            boolean hasData = false;
            for (String line : block.split("\n")) {
                if (line.startsWith("event:")) {
                    event = stripOptionalLeadingSpace(line.substring("event:".length()));
                } else if (line.startsWith("id:")) {
                    id = stripOptionalLeadingSpace(line.substring("id:".length()));
                } else if (line.startsWith("data:")) {
                    if (hasData) {
                        data.append('\n');
                    }
                    data.append(stripOptionalLeadingSpace(line.substring("data:".length())));
                    hasData = true;
                }
            }
            frames.add(new ParsedSseFrame(event, id, hasData ? data.toString() : null));
        }
        return frames;
    }

    private static String stripOptionalLeadingSpace(String value) {
        return value.startsWith(" ") ? value.substring(1) : value;
    }

    private static void assertDeviceEventFrame(ParsedSseFrame frame, String expectedEvent,
                                               String expectedEventId, String expectedRevision) throws Exception {
        assertEquals(expectedEvent, frame.event());
        assertEquals(expectedEventId + ":" + expectedRevision, frame.id());
        assertNotNull(frame.data());
        assertFalse(frame.data().contains("\n"), "Wire data must be single-line JSON");
        JsonNode json = JACKSON.readTree(frame.data());
        assertEquals(Set.of("eventId", "eventType", "revision"), fieldNames(json));
        assertEquals(expectedEventId, json.required("eventId").asText());
        assertEquals(DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE, json.required("eventType").asText());
        assertTrue(json.required("revision").isTextual(), "revision must be serialized as decimal string");
        assertEquals(expectedRevision, json.required("revision").asText());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
