package io.github.lunasaw.voglander.web.api.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.client.domain.event.ActiveSubscription;
import io.github.lunasaw.voglander.client.domain.event.SubscriptionWrite;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignal.NameValuePair;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.domain.event.ResolvedEventSource;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventDedupStrategyEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventProtocolEnum;
import io.github.lunasaw.voglander.common.enums.event.DeviceSignalTypeEnum;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.RoleDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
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
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.UserService;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.EventRegistrationIdentityStore;
import io.github.lunasaw.voglander.repository.event.EventResourceAclStore;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer;
import io.github.lunasaw.voglander.service.event.DeviceEventQueryService;
import io.github.lunasaw.voglander.web.api.event.assembler.DeviceEventWebAssembler;
import io.github.lunasaw.voglander.web.api.event.controller.DeviceEventController;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@DisplayName("PR-5 HTTP Query API — 17 SharedApifox Bindings & E13/E19/E21/E27 Contract Suite")
class DeviceEventHttpContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SITE_ID = "site-shanghai-01";
    private static final String DEVICE_ID = "34020000001320000011";
    private static final String CHANNEL_ID = "34020000001320000001";
    private static final String CHANNEL_ID_2 = "34020000001320000002";
    private static final String ONVIF_TOPIC_URI = "http://www.onvif.org/ver10/topics";
    private static final String ONVIF_TOPIC_PATH = "RuleEngine/CellMotionDetector/Motion";
    private static final String ONVIF_ORIGINAL_TYPE = "ONVIF/" + ONVIF_TOPIC_URI + "/" + ONVIF_TOPIC_PATH;
    private static final String GB_ORIGINAL_TYPE = "GB28181/Notify.Alarm;AlarmMethod=5;Info.AlarmType=2";
    private static final List<NameValuePair> LOCKED_SOURCES = List.of(
        new NameValuePair("Rule", "MyMotionDetectorRule"),
        new NameValuePair("VideoSourceConfigurationToken", "VSC_1")
    );
    private static final String LOCKED_SKEY1 =
        "3f497f295c1720f7ef33210db5bba8fd8ce1a124ac287a7c04f2c92051ffbb39";
    private static final Instant CLOCK_NOW = Instant.now();

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private DeviceEventStore eventStore;
    private EventPlatformProperties platformProperties;
    private EventRegistrationIdentityManager regManager;
    private LeaseAwareRegistry registry;
    private EventResourceAclManager aclManager;
    private DeviceEventManager eventManager;
    private DeviceEventQueryService queryService;
    private DeviceEventController controller;
    private JwtAuthInterceptor interceptor;
    private MockMvc mvc;

    private final Map<Long, UserDTO> users = new LinkedHashMap<>();
    private final Map<Long, Set<String>> activeRolePermissions = new HashMap<>();
    private final Set<String> revokedSessions = new HashSet<>();

    private String siteAdminToken;
    private String noPermToken;
    private String disabledRoleToken;
    private String zeroAclToken;
    private String channel1OnlyToken;
    private String revokedToken;
    private String expiredToken;

    private ResolvedEventSource onvifChannelReg;
    private ResolvedEventSource gbChannel1Reg;
    private ResolvedEventSource gbChannel2Reg;
    private ResolvedEventSource gbDeviceOnlyReg;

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
        Path dbFile = tempDir.resolve("device-event-http.db");
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + dbFile + "?busy_timeout=10000");
        ds.setDriverClassName("org.sqlite.JDBC");
        SqliteSchemaInitializer init = new SqliteSchemaInitializer();
        org.springframework.test.util.ReflectionTestUtils.setField(init, "dataSource", ds);
        init.initSchemaIfEmpty();
        this.jdbc = new JdbcTemplate(ds);

        this.eventStore = new DeviceEventStore(jdbc);
        this.platformProperties = new EventPlatformProperties();
        this.platformProperties.setSiteId(SITE_ID);
        Clock fixedClock = Clock.fixed(CLOCK_NOW, ZoneOffset.UTC);

        EventRegistrationIdentityStore regStore = new EventRegistrationIdentityStore(jdbc);
        this.regManager = new EventRegistrationIdentityManager(regStore, platformProperties, fixedClock);
        this.registry = new LeaseAwareRegistry(regManager);
        this.registry.setWildcardLease("sub-epoch-1", CLOCK_NOW.plus(Duration.ofHours(1)));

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

        AuthService authService = mock(AuthService.class);
        when(authService.getUserByToken(anyString())).thenAnswer(inv -> {
            String rawToken = inv.getArgument(0);
            JwtUtils.Session session = JwtUtils.parseSession(rawToken);
            if (session == null || revokedSessions.contains(session.id())) {
                return null;
            }
            UserDTO user = users.get(session.userId());
            if (user == null || !Integer.valueOf(1).equals(user.getStatus())) {
                return null;
            }
            return user;
        });
        when(authService.hasActiveRolePermission(anyLong(), anyString())).thenAnswer(inv -> {
            long uid = inv.getArgument(0);
            String perm = inv.getArgument(1);
            return activeRolePermissions.getOrDefault(uid, Set.of()).contains(perm);
        });

        this.aclManager = new EventResourceAclManager(aclStore, userService, userManager, fixedClock);

        DeviceEventCanonicalCodec codec = new DeviceEventCanonicalCodec();
        DeviceEventClockValidator clockValidator = new DeviceEventClockValidator();
        DeviceEventStateMachine stateMachine = new DeviceEventStateMachine(codec);
        DeviceEventDiagnostics diagnostics = new DeviceEventDiagnostics();
        ApplicationEventPublisher publisher = event -> { };
        this.eventManager = new DeviceEventManager(
            eventStore, registry, stateMachine, codec, clockValidator, diagnostics, publisher,
            fixedClock, 3, 0L, millis -> { }
        );

        this.queryService = new DeviceEventQueryService(registry, aclManager, eventManager);
        this.controller = new DeviceEventController(queryService, new DeviceEventWebAssembler());
        this.interceptor = new JwtAuthInterceptor(authService);
        this.mvc = standaloneSetup(withControllerAdvice(controller))
            .addInterceptors(interceptor)
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

        // Register test users & JWT tokens
        siteAdminToken = registerUser(10L, "site-admin", 1, List.of(role(100L, 1)), Set.of("Device:Device:Query"));
        noPermToken = registerUser(11L, "no-perm", 1, List.of(role(101L, 1)), Set.of("Device:Device:Other"));
        disabledRoleToken = registerUser(12L, "disabled-role", 1, List.of(role(102L, 0)), Set.of());
        zeroAclToken = registerUser(13L, "zero-acl", 1, List.of(role(103L, 1)), Set.of("Device:Device:Query"));
        channel1OnlyToken = registerUser(14L, "channel1-only", 1, List.of(role(104L, 1)), Set.of("Device:Device:Query"));

        String revokedSid = "sid-revoked-" + UUID.randomUUID();
        revokedToken = JwtUtils.generateAccessToken(10L, "site-admin", revokedSid, CLOCK_NOW);
        revokedSessions.add(revokedSid);

        expiredToken = JwtUtils.generateAccessToken(10L, "site-admin", "sid-expired",
            CLOCK_NOW.minus(Duration.ofHours(48)));

        // Register devices & channels
        regManager.syncDeviceRegistration("ONVIF", DEVICE_ID, "onvif-ep-v1", ZoneOffset.UTC);
        onvifChannelReg = regManager.syncChannelRegistration("ONVIF", DEVICE_ID, CHANNEL_ID, "onvif-ch1-v1");

        gbDeviceOnlyReg = regManager.syncDeviceRegistration("GB28181", DEVICE_ID, "gb-ep-v1", ZoneOffset.UTC);
        gbChannel1Reg = regManager.syncChannelRegistration("GB28181", DEVICE_ID, CHANNEL_ID, "gb-ch1-v1");
        gbChannel2Reg = regManager.syncChannelRegistration("GB28181", DEVICE_ID, CHANNEL_ID_2, "gb-ch2-v1");

        // Grant site-level ALLOW to user 10 (site-admin)
        aclManager.grant(PrincipalType.USER, 10L, SITE_ID, ScopeType.SITE, null, null, Effect.ALLOW);
        // Grant channel-1-only ALLOW to user 14 (channel1-only) on GB28181 ch1
        aclManager.grant(PrincipalType.USER, 14L, SITE_ID, ScopeType.CHANNEL,
            gbChannel1Reg.registrationId(), gbChannel1Reg.channelRegistrationId(), Effect.ALLOW);
    }

    // -------------------------------------------------------------------------
    // 1. All 17 SharedApifox Bindings Verification
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("17 SharedApifox bindings: page/get/types success, empty, invalid, unauthorized, forbidden, notFound, error")
    void allSeventeenSharedApifoxBindingsMatchWireContract() throws Exception {
        // 1. page.empty (empty DB)
        var pageEmptySpec = SharedApifox.response("device-event.v1.page.empty", "POST", "/api/v1/events/page");
        JsonNode pageEmptyActual = assertJsonResponse(
            performPost("/api/v1/events/page", siteAdminToken, "{}"),
            pageEmptySpec.status(), true);
        assertEquals(JSON.readTree(pageEmptySpec.body()), pageEmptyActual);

        // Seed exact ONVIF ENDED event matching Apifox fixture timestamps & fields:
        // occurred=1767258003000 (2026-01-01T09:00:03.000000000Z)
        // received=1767258003050 (2026-01-01T09:00:03.050000000Z)
        // obs/ended/updated=1767258009000 (2026-01-01T09:00:09.000000000Z)
        // durationMs=6000, revision="3", description=null, sourceLevel=null
        String onvifEventId = seedApifoxOnvifEndedEvent();

        // 2. page.success
        var pageSuccessSpec = SharedApifox.response("device-event.v1.page.success", "POST", "/api/v1/events/page");
        JsonNode pageSuccessExpected = JSON.readTree(pageSuccessSpec.body());
        JsonNode pageSuccessActual = assertJsonResponse(
            performPost("/api/v1/events/page", siteAdminToken,
                "{\"page\":1,\"size\":20,\"deviceId\":\"34020000001320000011\",\"channelId\":\"34020000001320000001\","
                    + "\"protocol\":\"ONVIF\",\"eventType\":\"motion.detected\",\"eventMode\":\"DURATION\","
                    + "\"status\":\"ENDED\",\"from\":1767258000000,\"to\":1767258012000}"),
            pageSuccessSpec.status(), true);
        assertEquals(0, pageSuccessActual.required("code").intValue());
        assertEquals("操作成功", pageSuccessActual.required("msg").textValue());
        assertEquals(1L, pageSuccessActual.at("/data/total").longValue());
        assertEquals(1, pageSuccessActual.at("/data/page").intValue());
        assertEquals(20, pageSuccessActual.at("/data/size").intValue());
        JsonNode expectedItem = pageSuccessExpected.at("/data/items/0");
        JsonNode actualItem = pageSuccessActual.at("/data/items/0");
        assertEventItemMatchesApifox(expectedItem, actualItem, onvifEventId);

        // 3. get.success
        var getSuccessSpec = SharedApifox.response("device-event.v1.get.success", "GET", "/api/v1/events/{eventId}");
        JsonNode getSuccessExpected = JSON.readTree(getSuccessSpec.body());
        JsonNode getSuccessActual = assertJsonResponse(
            performGet("/api/v1/events/" + onvifEventId, siteAdminToken),
            getSuccessSpec.status(), true);
        assertEquals(0, getSuccessActual.required("code").intValue());
        assertEquals("操作成功", getSuccessActual.required("msg").textValue());
        assertEventItemMatchesApifox(getSuccessExpected.required("data"), getSuccessActual.required("data"), onvifEventId);
        // Detail payload must be 100% identical to page item
        assertEquals(actualItem, getSuccessActual.required("data"));

        // 4. types.success
        var typesSuccessSpec = SharedApifox.response("device-event.v1.types.success", "GET", "/api/v1/events/types");
        JsonNode typesSuccessActual = assertJsonResponse(
            performGet("/api/v1/events/types", siteAdminToken),
            typesSuccessSpec.status(), true);
        assertEquals(JSON.readTree(typesSuccessSpec.body()), typesSuccessActual);

        // 5-7. invalid (400 / 600001, no data)
        var pageInvalidSpec = SharedApifox.response("device-event.v1.page.invalid", "POST", "/api/v1/events/page");
        assertErrorMatchesApifox(performPost("/api/v1/events/page", siteAdminToken, "{\"unknown\":1}"), pageInvalidSpec);

        var getInvalidSpec = SharedApifox.response("device-event.v1.get.invalid", "GET", "/api/v1/events/{eventId}");
        assertErrorMatchesApifox(performGet("/api/v1/events/" + onvifEventId + "?foo=bar", siteAdminToken), getInvalidSpec);

        var typesInvalidSpec = SharedApifox.response("device-event.v1.types.invalid", "GET", "/api/v1/events/types");
        assertErrorMatchesApifox(performGet("/api/v1/events/types?foo=bar", siteAdminToken), typesInvalidSpec);

        // 8-10. unauthorized (401 / 401, no data)
        var pageUnauthSpec = SharedApifox.response("device-event.v1.page.unauthorized", "POST", "/api/v1/events/page");
        assertErrorMatchesApifox(performPost("/api/v1/events/page", null, "{}"), pageUnauthSpec);

        var getUnauthSpec = SharedApifox.response("device-event.v1.get.unauthorized", "GET", "/api/v1/events/{eventId}");
        assertErrorMatchesApifox(performGet("/api/v1/events/" + onvifEventId, null), getUnauthSpec);

        var typesUnauthSpec = SharedApifox.response("device-event.v1.types.unauthorized", "GET", "/api/v1/events/types");
        assertErrorMatchesApifox(performGet("/api/v1/events/types", null), typesUnauthSpec);

        // 11-13. forbidden (403 / 403, no data)
        var pageForbiddenSpec = SharedApifox.response("device-event.v1.page.forbidden", "POST", "/api/v1/events/page");
        assertErrorMatchesApifox(performPost("/api/v1/events/page", noPermToken, "{}"), pageForbiddenSpec);

        var getForbiddenSpec = SharedApifox.response("device-event.v1.get.forbidden", "GET", "/api/v1/events/{eventId}");
        assertErrorMatchesApifox(performGet("/api/v1/events/" + onvifEventId, noPermToken), getForbiddenSpec);

        var typesForbiddenSpec = SharedApifox.response("device-event.v1.types.forbidden", "GET", "/api/v1/events/types");
        assertErrorMatchesApifox(performGet("/api/v1/events/types", noPermToken), typesForbiddenSpec);

        // 14. get.notFound (404 / 404, no data)
        var getNotFoundSpec = SharedApifox.response("device-event.v1.get.notFound", "GET", "/api/v1/events/{eventId}");
        assertErrorMatchesApifox(performGet("/api/v1/events/ffffffffffffffffffffffffffffffff", siteAdminToken), getNotFoundSpec);

        // 15-17. error (500 / 500, no data, sanitized message)
        DeviceEventQueryService failingService = mock(DeviceEventQueryService.class);
        when(failingService.page(any(), any())).thenThrow(new RuntimeException("secret db failure: token=abc"));
        when(failingService.getById(any(), anyString())).thenThrow(new RuntimeException("secret db failure: password=xyz"));
        when(failingService.listTypes()).thenThrow(new RuntimeException("secret internal failure"));
        MockMvc errorMvc = standaloneSetup(
                withControllerAdvice(new DeviceEventController(failingService, new DeviceEventWebAssembler())))
            .addInterceptors(interceptor)
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

        var pageErrorSpec = SharedApifox.response("device-event.v1.page.error", "POST", "/api/v1/events/page");
        assertErrorMatchesApifox(
            errorMvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andReturn().getResponse(),
            pageErrorSpec);

        var getErrorSpec = SharedApifox.response("device-event.v1.get.error", "GET", "/api/v1/events/{eventId}");
        assertErrorMatchesApifox(
            errorMvc.perform(get("/api/v1/events/" + onvifEventId)
                .servletPath("/api/v1/events/" + onvifEventId)
                .header("Authorization", "Bearer " + siteAdminToken)).andReturn().getResponse(),
            getErrorSpec);

        var typesErrorSpec = SharedApifox.response("device-event.v1.types.error", "GET", "/api/v1/events/types");
        assertErrorMatchesApifox(
            errorMvc.perform(get("/api/v1/events/types")
                .servletPath("/api/v1/events/types")
                .header("Authorization", "Bearer " + siteAdminToken)).andReturn().getResponse(),
            typesErrorSpec);
    }

    // -------------------------------------------------------------------------
    // 2. E13: Bearer-Only Auth, Active-Role Permission, Partial Channel ACL, 404 Non-Leak
    // -------------------------------------------------------------------------

    private DeviceEventManager interceptCompletedQuery() {
        DeviceEventManager manager = spy(eventManager);
        var service = new DeviceEventQueryService(registry, aclManager, manager);
        mvc = standaloneSetup(withControllerAdvice(new DeviceEventController(service, new DeviceEventWebAssembler())))
            .addInterceptors(interceptor)
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        return manager;
    }

    @Test
    void pageRechecksChannelDenyAndRecomputesItsTotalBeforeReturning() throws Exception {
        seedApifoxOnvifEndedEvent();
        String retained = ingestGbEvent(gbChannel1Reg, "门口摄像机", "通道1", "1001",
            "2026-01-01T09:00:01.000000000Z", "2026-01-01T09:00:01.050000000Z");
        DeviceEventManager manager = interceptCompletedQuery();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            aclManager.grant(PrincipalType.USER, 10L, SITE_ID, ScopeType.CHANNEL,
                onvifChannelReg.registrationId(), onvifChannelReg.channelRegistrationId(), Effect.DENY);
            return result;
        }).doCallRealMethod().when(manager).queryAuthorizedPage(any(), any());
        var page = assertJsonResponse(performPost("/api/v1/events/page", siteAdminToken, "{}"), 200, true);
        assertEquals(1L, page.at("/data/total").longValue());
        assertEquals(1, page.at("/data/items").size());
        assertEquals(retained, page.at("/data/items/0/eventId").textValue());
    }

    @Test
    void pageDropsRowsOnFunctionalPermissionLossAfterTheSql() throws Exception {
        seedApifoxOnvifEndedEvent();
        DeviceEventManager manager = interceptCompletedQuery();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            activeRolePermissions.remove(10L);
            return result;
        }).when(manager).queryAuthorizedPage(any(), any());
        assertErrorMatchesApifox(performPost("/api/v1/events/page", siteAdminToken, "{}"),
            SharedApifox.response("device-event.v1.page.forbidden", "POST", "/api/v1/events/page"));
    }

    @Test
    void detailRechecksSessionAfterReadAndRejectsRevokedSid() throws Exception {
        String id = seedApifoxOnvifEndedEvent();
        DeviceEventManager manager = interceptCompletedQuery();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            revokedSessions.add(JwtUtils.parseSession(siteAdminToken).id());
            return result;
        }).when(manager).getAuthorizedEvent(anyString(), any());
        assertErrorMatchesApifox(performGet("/api/v1/events/" + id, siteAdminToken),
            SharedApifox.response("device-event.v1.get.unauthorized", "GET", "/api/v1/events/{eventId}"));
    }

    @Test
    void detailReturnsForbiddenWhenTheActiveRoleLosesItsFunctionAfterTheRead() throws Exception {
        String id = seedApifoxOnvifEndedEvent();
        DeviceEventManager manager = interceptCompletedQuery();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            activeRolePermissions.remove(10L);
            return result;
        }).when(manager).getAuthorizedEvent(anyString(), any());
        assertErrorMatchesApifox(performGet("/api/v1/events/" + id, siteAdminToken),
            SharedApifox.response("device-event.v1.get.forbidden", "GET", "/api/v1/events/{eventId}"));
    }

    @Test
    void detailHidesTheReadIfResourceIsRevokedBeforeReturn() throws Exception {
        String id = seedApifoxOnvifEndedEvent();
        DeviceEventManager manager = interceptCompletedQuery();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            aclManager.grant(PrincipalType.USER, 10L, SITE_ID, ScopeType.SITE, null, null, Effect.DENY);
            return result;
        }).when(manager).getAuthorizedEvent(anyString(), any());
        assertErrorMatchesApifox(performGet("/api/v1/events/" + id, siteAdminToken),
            SharedApifox.response("device-event.v1.get.notFound", "GET", "/api/v1/events/{eventId}"));
    }

    @Test
    @DisplayName("E13: Bearer-only auth (reject ?token=, body token, malformed, expired, revoked) and ACL boundaries")
    void e13AuthAndPartialChannelAclBoundaries() throws Exception {
        String ch1EventId = ingestGbEvent(gbChannel1Reg, "门口摄像机", "通道1", "1001",
            "2026-01-01T09:00:01.000000000Z", "2026-01-01T09:00:01.050000000Z");
        String ch2EventId = ingestGbEvent(gbChannel2Reg, "门口摄像机", "通道2", "1002",
            "2026-01-01T09:00:02.000000000Z", "2026-01-01T09:00:02.050000000Z");
        String devOnlyEventId = ingestGbEvent(gbDeviceOnlyReg, "门口摄像机", null, "1003",
            "2026-01-01T09:00:03.000000000Z", "2026-01-01T09:00:03.050000000Z");

        var unauthPage = SharedApifox.response("device-event.v1.page.unauthorized", "POST", "/api/v1/events/page");
        var unauthGet = SharedApifox.response("device-event.v1.get.unauthorized", "GET", "/api/v1/events/{eventId}");
        var unauthTypes = SharedApifox.response("device-event.v1.types.unauthorized", "GET", "/api/v1/events/types");

        // Reject query ?token= without Bearer on all 3 endpoints
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page?token=" + siteAdminToken)
                .servletPath("/api/v1/events/page")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andReturn().getResponse(), unauthPage);
        assertErrorMatchesApifox(
            mvc.perform(get("/api/v1/events/" + ch1EventId + "?token=" + siteAdminToken)
                .servletPath("/api/v1/events/" + ch1EventId)).andReturn().getResponse(), unauthGet);
        assertErrorMatchesApifox(
            mvc.perform(get("/api/v1/events/types?token=" + siteAdminToken)
                .servletPath("/api/v1/events/types")).andReturn().getResponse(), unauthTypes);

        // Reject body token without Bearer
        assertErrorMatchesApifox(
            performPost("/api/v1/events/page", null, "{\"token\":\"" + siteAdminToken + "\"}"), unauthPage);

        // Reject malformed Bearer, lowercase bearer, expired token, revoked sid
        for (String badHeader : List.of("Basic dXNlcjpwYXNz", "Bearer", "Bearer ", "bearer " + siteAdminToken,
            "Bearer not-a-jwt", "Bearer " + expiredToken, "Bearer " + revokedToken)) {
            assertErrorMatchesApifox(
                mvc.perform(post("/api/v1/events/page")
                    .servletPath("/api/v1/events/page")
                    .header("Authorization", badHeader)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")).andReturn().getResponse(), unauthPage);
            assertErrorMatchesApifox(
                mvc.perform(get("/api/v1/events/" + ch1EventId)
                    .servletPath("/api/v1/events/" + ch1EventId)
                    .header("Authorization", badHeader)).andReturn().getResponse(), unauthGet);
            assertErrorMatchesApifox(
                mvc.perform(get("/api/v1/events/types")
                    .servletPath("/api/v1/events/types")
                    .header("Authorization", badHeader)).andReturn().getResponse(), unauthTypes);
        }

        // Disabled role -> 403 on all 3 endpoints
        var forbPage = SharedApifox.response("device-event.v1.page.forbidden", "POST", "/api/v1/events/page");
        var forbGet = SharedApifox.response("device-event.v1.get.forbidden", "GET", "/api/v1/events/{eventId}");
        var forbTypes = SharedApifox.response("device-event.v1.types.forbidden", "GET", "/api/v1/events/types");
        assertErrorMatchesApifox(performPost("/api/v1/events/page", disabledRoleToken, "{}"), forbPage);
        assertErrorMatchesApifox(performGet("/api/v1/events/" + ch1EventId, disabledRoleToken), forbGet);
        assertErrorMatchesApifox(performGet("/api/v1/events/types", disabledRoleToken), forbTypes);

        // Zero ACL with Device:Device:Query -> page=403, get=404 (no existence leak), types=200
        var notFoundGet = SharedApifox.response("device-event.v1.get.notFound", "GET", "/api/v1/events/{eventId}");
        assertErrorMatchesApifox(performPost("/api/v1/events/page", zeroAclToken, "{}"), forbPage);
        assertErrorMatchesApifox(performGet("/api/v1/events/" + ch1EventId, zeroAclToken), notFoundGet);
        assertJsonResponse(performGet("/api/v1/events/types", zeroAclToken), 200, true);

        // Partial channel ACL (ch1 only): hides ch2 AND hides device-level event, total == 1
        JsonNode ch1Page = assertJsonResponse(performPost("/api/v1/events/page", channel1OnlyToken, "{}"), 200, true);
        assertEquals(1L, ch1Page.at("/data/total").longValue());
        assertEquals(1, ch1Page.at("/data/items").size());
        assertEquals(ch1EventId, ch1Page.at("/data/items/0/eventId").textValue());

        // Partial channel ACL detail: ch1=200, ch2=404, device-level=404, missing=404 (identical 404 body)
        JsonNode ch1Detail = assertJsonResponse(performGet("/api/v1/events/" + ch1EventId, channel1OnlyToken), 200, true);
        assertEquals(ch1EventId, ch1Detail.at("/data/eventId").textValue());
        // Verify GB28181 explicit null wire fields on detail
        assertTrue(ch1Detail.at("/data").has("sourceKey") && ch1Detail.at("/data/sourceKey").isNull());
        assertTrue(ch1Detail.at("/data").has("lastObservedTime") && ch1Detail.at("/data/lastObservedTime").isNull());
        assertTrue(ch1Detail.at("/data").has("endedTime") && ch1Detail.at("/data/endedTime").isNull());
        assertTrue(ch1Detail.at("/data").has("durationMs") && ch1Detail.at("/data/durationMs").isNull());
        assertTrue(ch1Detail.at("/data").has("description") && ch1Detail.at("/data/description").isNull());
        assertTrue(ch1Detail.at("/data").has("sourceLevel") && ch1Detail.at("/data/sourceLevel").isNull());

        assertErrorMatchesApifox(performGet("/api/v1/events/" + ch2EventId, channel1OnlyToken), notFoundGet);
        assertErrorMatchesApifox(performGet("/api/v1/events/" + devOnlyEventId, channel1OnlyToken), notFoundGet);
        assertErrorMatchesApifox(performGet("/api/v1/events/nonexistent-opaque-id", channel1OnlyToken), notFoundGet);

        // Site admin sees all 3 events, including device-level event with explicit null channelId & channelName
        JsonNode adminPage = assertJsonResponse(performPost("/api/v1/events/page", siteAdminToken, "{}"), 200, true);
        assertEquals(3L, adminPage.at("/data/total").longValue());
        JsonNode devOnlyItem = adminPage.at("/data/items/0");
        assertEquals(devOnlyEventId, devOnlyItem.required("eventId").textValue());
        assertTrue(devOnlyItem.has("channelId") && devOnlyItem.get("channelId").isNull());
        assertTrue(devOnlyItem.has("channelName") && devOnlyItem.get("channelName").isNull());

        // Unconfigured siteId fails closed: page=403, get=404
        platformProperties.setSiteId("");
        try {
            assertErrorMatchesApifox(performPost("/api/v1/events/page", siteAdminToken, "{}"), forbPage);
            assertErrorMatchesApifox(performGet("/api/v1/events/" + ch1EventId, siteAdminToken), notFoundGet);
        } finally {
            platformProperties.setSiteId(SITE_ID);
        }
    }

    // -------------------------------------------------------------------------
    // 3. E19: Nanosecond Same-Millisecond Ordering, [from, to) Half-Open, Beyond-Last-Page, Types Route
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("E19: Same-millisecond nanosecond ordering, [from, to) bounds, beyond-last-page total, static /types precedence")
    void e19OrderingWindowPaginationAndRoutePrecedence() throws Exception {
        // Insert 3 events in the SAME millisecond (1767258003000) with distinct nanoseconds, plus 1 exact-to boundary event.
        // Force deterministic eventIds where the EARLIER nanosecond has a LARGER eventId to prove nanosecond ordering wins!
        String earlyNanoId = "ffffffffffffffffffffffffffffff01"; // .000100000Z
        String midNanoId = "11111111111111111111111111111102";   // .000500000Z
        String lateNanoId = "00000000000000000000000000000003";  // .000900000Z
        String exactEndId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa04";  // 1767258004000 (.000000000Z)

        String sourceId = ensureGbSourceRow(gbChannel1Reg);
        insertDirectEventRow(earlyNanoId, sourceId, gbChannel1Reg,
            "2026-01-01T09:00:03.000100000Z", "2026-01-01T09:00:03.050000000Z");
        insertDirectEventRow(midNanoId, sourceId, gbChannel1Reg,
            "2026-01-01T09:00:03.000500000Z", "2026-01-01T09:00:03.050000000Z");
        insertDirectEventRow(lateNanoId, sourceId, gbChannel1Reg,
            "2026-01-01T09:00:03.000900000Z", "2026-01-01T09:00:03.050000000Z");
        insertDirectEventRow(exactEndId, sourceId, gbChannel1Reg,
            "2026-01-01T09:00:04.000000000Z", "2026-01-01T09:00:04.050000000Z");

        // Half-open [1767258003000, 1767258004000): includes all 3 in ms 1767258003000, EXCLUDES exactEndId at 1767258004000
        JsonNode windowPage = assertJsonResponse(
            performPost("/api/v1/events/page", siteAdminToken,
                "{\"from\":1767258003000,\"to\":1767258004000,\"page\":1,\"size\":10}"),
            200, true);
        assertEquals(3L, windowPage.at("/data/total").longValue());
        assertEquals(3, windowPage.at("/data/items").size());
        assertEquals(lateNanoId, windowPage.at("/data/items/0/eventId").textValue());
        assertEquals(midNanoId, windowPage.at("/data/items/1/eventId").textValue());
        assertEquals(earlyNanoId, windowPage.at("/data/items/2/eventId").textValue());
        // All 3 truncate to the exact same occurredTime millisecond
        for (int i = 0; i < 3; i++) {
            assertEquals(1767258003000L, windowPage.at("/data/items/" + i + "/occurredTime").longValue());
        }

        // Exact start inclusion: [1767258004000, 1767258004001) includes exactEndId
        JsonNode startIncluded = assertJsonResponse(
            performPost("/api/v1/events/page", siteAdminToken,
                "{\"from\":1767258004000,\"to\":1767258004001}"),
            200, true);
        assertEquals(1L, startIncluded.at("/data/total").longValue());
        assertEquals(exactEndId, startIncluded.at("/data/items/0/eventId").textValue());

        // Extreme valid wire millis bounds [-62135596800000, 253402300799999] accepted
        JsonNode fullRange = assertJsonResponse(
            performPost("/api/v1/events/page", siteAdminToken,
                "{\"from\":-62135596800000,\"to\":253402300799999,\"page\":1,\"size\":100}"),
            200, true);
        assertEquals(4L, fullRange.at("/data/total").longValue());

        // Beyond-last-page preserves authorized total and returns empty items array
        JsonNode beyondPage = assertJsonResponse(
            performPost("/api/v1/events/page", siteAdminToken,
                "{\"from\":1767258003000,\"to\":1767258004000,\"page\":5,\"size\":2}"),
            200, true);
        assertEquals(3L, beyondPage.at("/data/total").longValue());
        assertEquals(5, beyondPage.at("/data/page").intValue());
        assertEquals(2, beyondPage.at("/data/size").intValue());
        assertTrue(beyondPage.at("/data/items").isArray());
        assertEquals(0, beyondPage.at("/data/items").size());

        // Static /api/v1/events/types takes precedence over /api/v1/events/{eventId}
        var typesSpec = SharedApifox.response("device-event.v1.types.success", "GET", "/api/v1/events/types");
        JsonNode typesActual = assertJsonResponse(performGet("/api/v1/events/types", siteAdminToken), 200, true);
        assertEquals(JSON.readTree(typesSpec.body()), typesActual);
    }

    // -------------------------------------------------------------------------
    // 4. E21: Exhaustive Input Validation Matrix (All 400 / 600001 with NO data)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("E21: Exhaustive invalid body, explicit null, unknown fields/params, types, ranges, enums -> 400 / 600001")
    void e21StrictInputValidationRejectsAllInvalidPayloadsAndParams() throws Exception {
        ingestGbEvent(gbChannel1Reg, "门口摄像机", "通道1", "1801",
            "2026-01-01T09:00:01.000000000Z", "2026-01-01T09:00:01.050000000Z");
        var before = businessSnapshot();
        assertTrue(before.stream().noneMatch(List::isEmpty));

        var pageInvalid = SharedApifox.response("device-event.v1.page.invalid", "POST", "/api/v1/events/page");
        var getInvalid = SharedApifox.response("device-event.v1.get.invalid", "GET", "/api/v1/events/{eventId}");
        var typesInvalid = SharedApifox.response("device-event.v1.types.invalid", "GET", "/api/v1/events/types");

        String tooLong65 = "a".repeat(65);
        List<String> invalidPageBodies = List.of(
            "",
            "{invalid json",
            "null",
            "[]",
            "123",
            "\"text\"",
            "true",
            // Unknown fields (including forbidden internal/auth fields)
            "{\"unknown\":1}",
            "{\"siteId\":\"site-shanghai-01\"}",
            "{\"registrationId\":\"00000000000000000000000000000001\"}",
            "{\"token\":\"abc\"}",
            // Explicit null on every allowed field
            "{\"page\":null}",
            "{\"size\":null}",
            "{\"deviceId\":null}",
            "{\"channelId\":null}",
            "{\"protocol\":null}",
            "{\"eventType\":null}",
            "{\"eventMode\":null}",
            "{\"status\":null}",
            "{\"from\":null}",
            "{\"to\":null}",
            // Wrong JSON types for integers
            "{\"page\":\"1\"}",
            "{\"page\":1.0}",
            "{\"page\":1.5}",
            "{\"page\":true}",
            "{\"size\":\"20\"}",
            "{\"size\":20.0}",
            "{\"from\":\"1767258000000\"}",
            "{\"from\":1767258000000.5}",
            "{\"from\":999999999999999999999999}",
            "{\"to\":true}",
            // Out-of-range page/size
            "{\"page\":0}",
            "{\"page\":-1}",
            "{\"page\":100001}",
            "{\"size\":0}",
            "{\"size\":-5}",
            "{\"size\":101}",
            // Invalid deviceId / channelId & channelId without deviceId
            "{\"deviceId\":\"\"}",
            "{\"deviceId\":\"   \"}",
            "{\"deviceId\":123}",
            "{\"deviceId\":\"" + tooLong65 + "\"}",
            "{\"deviceId\":\"dev\\u0000id\"}",
            "{\"channelId\":\"" + CHANNEL_ID + "\"}",
            "{\"deviceId\":\"" + DEVICE_ID + "\",\"channelId\":\"\"}",
            "{\"deviceId\":\"" + DEVICE_ID + "\",\"channelId\":\"\\t \"}",
            "{\"deviceId\":\"" + DEVICE_ID + "\",\"channelId\":\"" + tooLong65 + "\"}",
            // Invalid enums
            "{\"protocol\":\"gb28181\"}",
            "{\"protocol\":\"RTSP\"}",
            "{\"protocol\":1}",
            "{\"eventType\":\"alarm\"}",
            "{\"eventType\":\"\"}",
            "{\"eventMode\":\"CONTINUOUS\"}",
            "{\"status\":\"OPEN\"}",
            // Invalid / out-of-range time bounds
            "{\"from\":-62135596800001}",
            "{\"to\":253402300800000}",
            "{\"from\":1767258000000,\"to\":1767258000000}",
            "{\"from\":1767258000001,\"to\":1767258000000}",
            // P2-2: Duplicate keys (including unicode-escaped duplicates), trailing tokens, trailing comma, whitespace-only body
            "   ",
            "{\"page\":null,\"page\":1}",
            "{\"page\":1,\"page\":2}",
            "{\"\\u0070age\":1,\"page\":2}",
            "{\"protocol\":\"INVALID\",\"protocol\":\"ONVIF\"}",
            "{\"protocol\":\"ONVIF\",\"protocol\":\"ONVIF\"}",
            "{}{}",
            "{} 1",
            "{\"page\":1} trailing",
            "{\"page\":1,}",
            "{\"page\":01}",
            "{\"page\":1e0}"
        );

        for (String badBody : invalidPageBodies) {
            assertErrorMatchesApifox(performPost("/api/v1/events/page", siteAdminToken, badBody), pageInvalid);
        }

        // P1-1: Content-Type & Accept boundary enforcement (unauth -> 401/401, auth bad/missing Content-Type -> 400/600001)
        var pageUnauth = SharedApifox.response("device-event.v1.page.unauthorized", "POST", "/api/v1/events/page");
        var typesUnauth = SharedApifox.response("device-event.v1.types.unauthorized", "GET", "/api/v1/events/types");

        // Unauthenticated with Content-Type: text/plain -> 401/401 (never bypassed by Spring 415)
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .contentType(MediaType.TEXT_PLAIN)
                .content("{}")).andReturn().getResponse(),
            pageUnauth);
        // Unauthenticated with omitted Content-Type -> 401/401
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .content("{}")).andReturn().getResponse(),
            pageUnauth);
        // Unauthenticated with Accept: text/plain -> 401/401 (never bypassed by Spring 406)
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Accept", MediaType.TEXT_PLAIN_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andReturn().getResponse(),
            pageUnauth);
        assertErrorMatchesApifox(
            mvc.perform(get("/api/v1/events/types")
                .servletPath("/api/v1/events/types")
                .header("Accept", MediaType.TEXT_PLAIN_VALUE)).andReturn().getResponse(),
            typesUnauth);

        // Authenticated with Content-Type: text/plain -> 400/600001
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .contentType(MediaType.TEXT_PLAIN)
                .content("{}")).andReturn().getResponse(),
            pageInvalid);
        // Authenticated with omitted Content-Type -> 400/600001
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .content("{}")).andReturn().getResponse(),
            pageInvalid);
        // Authenticated with Content-Type: application/x-www-form-urlencoded -> 400/600001
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .content("page=1")).andReturn().getResponse(),
            pageInvalid);
        // Authenticated with Content-Type: application/json;charset=UTF-8 -> 200/0
        assertJsonResponse(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .contentType("application/json;charset=UTF-8")
                .content("{}")).andReturn().getResponse(),
            200, true);
        // Authenticated with Accept: text/plain -> still returns application/json 200/0
        assertJsonResponse(
            mvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .header("Accept", MediaType.TEXT_PLAIN_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andReturn().getResponse(),
            200, true);

        // Unknown query parameter on POST /api/v1/events/page
        assertErrorMatchesApifox(
            mvc.perform(post("/api/v1/events/page?extra=1")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andReturn().getResponse(),
            pageInvalid);

        // Invalid GET /api/v1/events/{eventId} requests
        assertErrorMatchesApifox(performGet("/api/v1/events/6f5a0e2b49d246a0b6ebf5f8899b3a11?extra=1", siteAdminToken), getInvalid);
        assertErrorMatchesApifox(performGet("/api/v1/events/6f5a0e2b49d246a0b6ebf5f8899b3a11?flag", siteAdminToken), getInvalid);
        assertErrorMatchesApifox(performGet("/api/v1/events/" + tooLong65, siteAdminToken), getInvalid);
        assertErrorMatchesApifox(
            mvc.perform(get("/api/v1/events/{eventId}", "   ")
                .header("Authorization", "Bearer " + siteAdminToken)).andReturn().getResponse(),
            getInvalid);
        assertErrorMatchesApifox(
            mvc.perform(get("/api/v1/events/{eventId}", "abc def")
                .header("Authorization", "Bearer " + siteAdminToken)).andReturn().getResponse(),
            getInvalid);

        // Invalid GET /api/v1/events/types requests (unknown query params)
        assertErrorMatchesApifox(performGet("/api/v1/events/types?foo=bar", siteAdminToken), typesInvalid);
        assertErrorMatchesApifox(performGet("/api/v1/events/types?protocol=ONVIF", siteAdminToken), typesInvalid);
        assertErrorMatchesApifox(performGet("/api/v1/events/types?flag", siteAdminToken), typesInvalid);
        assertEquals(before, businessSnapshot());
    }

    private List<List<Map<String, Object>>> businessSnapshot() {
        return List.of(
            jdbc.queryForList("SELECT * FROM tb_event_source_state ORDER BY source_id"),
            jdbc.queryForList("SELECT * FROM tb_event ORDER BY event_id"),
            jdbc.queryForList("SELECT * FROM tb_event_signal ORDER BY signal_id"),
            jdbc.queryForList("SELECT * FROM tb_event_resource_acl ORDER BY rowid"),
            jdbc.queryForList("SELECT * FROM tb_device_registration_identity ORDER BY rowid"),
            jdbc.queryForList("SELECT * FROM tb_channel_registration_identity ORDER BY rowid"));
    }

    @Test
    @DisplayName("P2-1: Inactive/revoked session inside DeviceEventQueryService maps to HTTP 401 / 401 (not 403 / 403)")
    void p2InactiveSessionInsideQueryServiceReturns401() throws Exception {
        EventResourceAuthorizer inactiveAuthorizer = mock(EventResourceAuthorizer.class);
        when(inactiveAuthorizer.isSessionActive(any())).thenReturn(false);
        DeviceEventQueryService serviceWithInactiveSession =
            new DeviceEventQueryService(registry, inactiveAuthorizer, eventManager);
        MockMvc inactiveMvc = standaloneSetup(
                withControllerAdvice(new DeviceEventController(serviceWithInactiveSession, new DeviceEventWebAssembler())))
            .addInterceptors(interceptor)
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

        var pageUnauth = SharedApifox.response("device-event.v1.page.unauthorized", "POST", "/api/v1/events/page");
        var getUnauth = SharedApifox.response("device-event.v1.get.unauthorized", "GET", "/api/v1/events/{eventId}");

        assertErrorMatchesApifox(
            inactiveMvc.perform(post("/api/v1/events/page")
                .servletPath("/api/v1/events/page")
                .header("Authorization", "Bearer " + siteAdminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andReturn().getResponse(),
            pageUnauth);

        assertErrorMatchesApifox(
            inactiveMvc.perform(get("/api/v1/events/6f5a0e2b49d246a0b6ebf5f8899b3a11")
                .servletPath("/api/v1/events/6f5a0e2b49d246a0b6ebf5f8899b3a11")
                .header("Authorization", "Bearer " + siteAdminToken)).andReturn().getResponse(),
            getUnauth);
    }

    // -------------------------------------------------------------------------
    // 5. E27: Deleted Device Historical Readback & Generational Registration ACL Isolation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("E27: Deleted device historical event readable under old registration ACL; new generation does NOT inherit old ACL")
    void e27DeletedDeviceAndGenerationalAclIsolation() throws Exception {
        String reusedDeviceId = "34020000001320000099";
        String reusedChannelId = "34020000001320000088";

        // Generation 1 registration
        regManager.syncDeviceRegistration("GB28181", reusedDeviceId, "ep-gen1", ZoneOffset.UTC);
        ResolvedEventSource gen1Ch = regManager.syncChannelRegistration("GB28181", reusedDeviceId, reusedChannelId, "ch-gen1");

        String gen1UserToken = registerUser(20L, "gen1-user", 1, List.of(role(200L, 1)), Set.of("Device:Device:Query"));
        String gen2UserToken = registerUser(21L, "gen2-user", 1, List.of(role(201L, 1)), Set.of("Device:Device:Query"));
        aclManager.grant(PrincipalType.USER, 20L, SITE_ID, ScopeType.CHANNEL,
            gen1Ch.registrationId(), gen1Ch.channelRegistrationId(), Effect.ALLOW);

        String gen1EventId = ingestGbEvent(gen1Ch, "老摄像头名称", "老通道名称", "2001",
            "2026-01-01T09:10:00.000000000Z", "2026-01-01T09:10:00.050000000Z");

        // Delete generation 1 device -> historical event STILL readable by gen1User with preserved name snapshot
        regManager.markDeviceDeleted("GB28181", reusedDeviceId);
        JsonNode afterDeleteDetail = assertJsonResponse(performGet("/api/v1/events/" + gen1EventId, gen1UserToken), 200, true);
        assertEquals("老摄像头名称", afterDeleteDetail.at("/data/deviceName").textValue());
        assertEquals("老通道名称", afterDeleteDetail.at("/data/channelName").textValue());

        // Re-register SAME deviceId + SAME channelId as Generation 2
        regManager.syncDeviceRegistration("GB28181", reusedDeviceId, "ep-gen2", ZoneOffset.UTC);
        ResolvedEventSource gen2Ch = regManager.syncChannelRegistration("GB28181", reusedDeviceId, reusedChannelId, "ch-gen2");
        assertNotEquals(gen1Ch.registrationId(), gen2Ch.registrationId());
        assertNotEquals(gen1Ch.channelRegistrationId(), gen2Ch.channelRegistrationId());

        aclManager.grant(PrincipalType.USER, 21L, SITE_ID, ScopeType.CHANNEL,
            gen2Ch.registrationId(), gen2Ch.channelRegistrationId(), Effect.ALLOW);

        String gen2EventId = ingestGbEvent(gen2Ch, "新摄像头名称", "新通道名称", "2002",
            "2026-01-01T09:20:00.000000000Z", "2026-01-01T09:20:00.050000000Z");

        var notFoundGet = SharedApifox.response("device-event.v1.get.notFound", "GET", "/api/v1/events/{eventId}");

        // gen1User sees ONLY gen1EventId, NOT gen2EventId
        JsonNode gen1Page = assertJsonResponse(
            performPost("/api/v1/events/page", gen1UserToken,
                "{\"deviceId\":\"" + reusedDeviceId + "\",\"channelId\":\"" + reusedChannelId + "\"}"),
            200, true);
        assertEquals(1L, gen1Page.at("/data/total").longValue());
        assertEquals(gen1EventId, gen1Page.at("/data/items/0/eventId").textValue());
        assertErrorMatchesApifox(performGet("/api/v1/events/" + gen2EventId, gen1UserToken), notFoundGet);

        // gen2User sees ONLY gen2EventId, does NOT inherit gen1 ACL
        JsonNode gen2Page = assertJsonResponse(
            performPost("/api/v1/events/page", gen2UserToken,
                "{\"deviceId\":\"" + reusedDeviceId + "\",\"channelId\":\"" + reusedChannelId + "\"}"),
            200, true);
        assertEquals(1L, gen2Page.at("/data/total").longValue());
        assertEquals(gen2EventId, gen2Page.at("/data/items/0/eventId").textValue());
        assertErrorMatchesApifox(performGet("/api/v1/events/" + gen1EventId, gen2UserToken), notFoundGet);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private String seedApifoxOnvifEndedEvent() {
        // 1. ACTIVE at 2026-01-01T09:00:03.000000000Z (1767258003000), received at 1767258003050 -> rev 1
        DeviceSignal s1 = onvifSignalBuilder("1", DeviceSignalTypeEnum.ACTIVE, Boolean.TRUE,
            "2026-01-01T09:00:03.000000000Z", "2026-01-01T09:00:03.050000000Z").build();
        DeviceSignalIngestResult r1 = eventManager.ingest(s1);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r1.status(), "s1 must be accepted: " + r1.reason());

        // 2. ACTIVE update at 2026-01-01T09:00:06.000000000Z -> rev 2
        DeviceSignal s2 = onvifSignalBuilder("2", DeviceSignalTypeEnum.ACTIVE, Boolean.TRUE,
            "2026-01-01T09:00:06.000000000Z", "2026-01-01T09:00:06.050000000Z").build();
        DeviceSignalIngestResult r2 = eventManager.ingest(s2);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r2.status(), "s2 must be accepted: " + r2.reason());

        // 3. INACTIVE recovery at 2026-01-01T09:00:09.000000000Z (1767258009000) -> rev 3, ENDED
        DeviceSignal s3 = onvifSignalBuilder("3", DeviceSignalTypeEnum.INACTIVE, Boolean.FALSE,
            "2026-01-01T09:00:09.000000000Z", "2026-01-01T09:00:09.000000000Z").build();
        DeviceSignalIngestResult r3 = eventManager.ingest(s3);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, r3.status(), "s3 must be accepted: " + r3.reason());
        assertEquals(3L, r3.eventRevision());
        // Align updated_at in DB to 2026-01-01T09:00:09.000000000Z (1767258009000) for exact fixture comparison
        jdbc.update("UPDATE tb_event SET updated_at = ? WHERE event_id = ?",
            "2026-01-01T09:00:09.000000000Z", r3.eventId());
        return r3.eventId();
    }

    private DeviceSignal.Builder onvifSignalBuilder(String seq, DeviceSignalTypeEnum type, Boolean active,
                                                    String occurredAt, String receivedAt) {
        return DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.ONVIF)
            .siteId(SITE_ID)
            .deviceId(onvifChannelReg.deviceId())
            .channelId(onvifChannelReg.channelId())
            .registrationId(onvifChannelReg.registrationId())
            .channelRegistrationId(onvifChannelReg.channelRegistrationId())
            .authVersion(onvifChannelReg.authVersion())
            .deviceName("门口摄像机")
            .channelName("主码流")
            .eventType("motion.detected")
            .originalType(ONVIF_ORIGINAL_TYPE)
            .signalType(type)
            .active(active)
            .dedupStrategy(DeviceEventDedupStrategyEnum.ON1_SEQ)
            .captureEpoch(1L)
            .subscriptionEpoch("sub-epoch-1")
            .receivedAt(receivedAt)
            .rawOccurredAt(occurredAt)
            .sourceSequence(seq)
            .sequenceScope("seq-scope-1")
            .topicNamespaceUri(ONVIF_TOPIC_URI)
            .topicLocalPath(ONVIF_TOPIC_PATH)
            .stableSources(LOCKED_SOURCES)
            .stableKeys(List.of())
            .propertyName("IsMotion")
            .propertyOperation("Changed")
            .diagnosticAttributes(List.of(new NameValuePair("PropertyOperation", "Changed")));
    }

    private String ingestGbEvent(ResolvedEventSource source, String deviceName, String channelName,
                                 String sn, String occurredAt, String receivedAt) {
        DeviceSignal signal = DeviceSignal.builder()
            .protocol(DeviceEventProtocolEnum.GB28181)
            .siteId(SITE_ID)
            .deviceId(source.deviceId())
            .channelId(source.channelId())
            .registrationId(source.registrationId())
            .channelRegistrationId(source.channelRegistrationId())
            .authVersion(source.authVersion())
            .deviceName(deviceName)
            .channelName(channelName)
            .eventType("motion.detected")
            .originalType(GB_ORIGINAL_TYPE)
            .signalType(DeviceSignalTypeEnum.TRIGGER)
            .dedupStrategy(DeviceEventDedupStrategyEnum.GB1)
            .captureEpoch(1L)
            .receivedAt(receivedAt)
            .rawOccurredAt(occurredAt)
            .topicNamespaceUri("Notify.Alarm")
            .topicLocalPath("")
            .gbPacketDeviceId(source.channelId() != null ? source.channelId() : source.deviceId())
            .gbSn(sn)
            .gbAlarmMethod("5")
            .gbAlarmType("2")
            .diagnosticAttributes(List.of(new NameValuePair("AlarmMethod", "5"), new NameValuePair("AlarmType", "2")))
            .build();
        DeviceSignalIngestResult result = eventManager.ingest(signal);
        assertEquals(DeviceSignalIngestResult.Status.ACCEPTED, result.status(), "GB signal must be accepted: " + result.reason());
        return result.eventId();
    }

    private String ensureGbSourceRow(ResolvedEventSource reg) {
        String id = ingestGbEvent(reg, "测序设备", "测序通道", "9001",
            "2026-01-01T08:00:00.000000000Z", "2026-01-01T08:00:00.050000000Z");
        String sourceId = jdbc.queryForObject("SELECT source_id FROM tb_event WHERE event_id = ?", String.class, id);
        jdbc.update("DELETE FROM tb_event_signal WHERE event_id = ?", id);
        jdbc.update("DELETE FROM tb_event WHERE event_id = ?", id);
        return sourceId;
    }

    private void insertDirectEventRow(String eventId, String sourceId, ResolvedEventSource reg,
                                      String occurredAt, String receivedAt) {
        jdbc.update("""
            INSERT INTO tb_event (
                event_id, source_id, site_id, protocol, event_type, device_id, channel_id,
                device_name, channel_name, source_key, original_type, event_mode, status, revision,
                occurred_at, received_at, updated_at, last_observed_at, ended_at,
                description, source_level, correlation_key, last_sequence, sequence_scope, last_order_at
            ) VALUES (?, ?, ?, 'GB28181', 'motion.detected', ?, ?, '测序设备', '测序通道', NULL,
                ?, 'INSTANT', 'OCCURRED', 1, ?, ?, ?, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)
            """,
            eventId, sourceId, SITE_ID, reg.deviceId(), reg.channelId(),
            GB_ORIGINAL_TYPE, occurredAt, receivedAt, receivedAt);
    }

    private String registerUser(long userId, String username, int status, List<RoleDTO> roles, Set<String> perms) {
        UserDTO user = new UserDTO();
        user.setId(userId);
        user.setUsername(username);
        user.setStatus(status);
        user.setRoles(roles);
        user.setPermissions(new ArrayList<>(perms));
        users.put(userId, user);
        activeRolePermissions.put(userId, new HashSet<>(perms));
        return JwtUtils.generateAccessToken(userId, username, "sid-" + userId, CLOCK_NOW);
    }

    private static RoleDTO role(long id, int status) {
        RoleDTO r = new RoleDTO();
        r.setId(id);
        r.setStatus(status);
        return r;
    }

    private MockHttpServletResponse performPost(String path, String bearerToken, String body) throws Exception {
        MockHttpServletRequestBuilder req = post(path)
            .servletPath(path.contains("?") ? path.substring(0, path.indexOf('?')) : path)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body);
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return mvc.perform(req).andReturn().getResponse();
    }

    private MockHttpServletResponse performGet(String path, String bearerToken) throws Exception {
        MockHttpServletRequestBuilder req = get(path)
            .servletPath(path.contains("?") ? path.substring(0, path.indexOf('?')) : path);
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return mvc.perform(req).andReturn().getResponse();
    }

    private JsonNode assertJsonResponse(MockHttpServletResponse response, int expectedStatus, boolean expectNoStore) throws Exception {
        assertEquals(expectedStatus, response.getStatus(),
            () -> "Body=" + new String(response.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8));
        assertNotNull(response.getContentType());
        assertTrue(response.getContentType().startsWith("application/json"),
            () -> "Unexpected content-type: " + response.getContentType());
        if (expectNoStore) {
            assertEquals("no-store", response.getHeader("Cache-Control"));
        }
        return JSON.readTree(response.getContentAsByteArray());
    }

    private void assertErrorMatchesApifox(MockHttpServletResponse response, SharedApifox.Response spec) throws Exception {
        JsonNode actual = assertJsonResponse(response, spec.status(), true);
        JsonNode expected = JSON.readTree(spec.body());
        assertEquals(expected, actual);
        assertFalse(actual.has("data"), () -> "Error response must NOT contain 'data': " + actual);
        assertEquals(2, actual.size(), () -> "Error response must contain ONLY 'code' and 'msg': " + actual);
    }

    private void assertEventItemMatchesApifox(JsonNode expectedItem, JsonNode actualItem, String expectedEventId) {
        // Exact 23-field key set equality
        assertEquals(fieldNames(expectedItem), fieldNames(actualItem));
        assertEquals(23, actualItem.size());

        // Event ID format & value
        assertEquals(expectedEventId, actualItem.required("eventId").textValue());
        assertTrue(expectedEventId.matches("^[0-9a-f]{32}$"));

        // Exact string & wire-type assertions matching Apifox fixture
        assertEquals(expectedItem.required("eventType"), actualItem.required("eventType"));
        assertEquals(expectedItem.required("eventName"), actualItem.required("eventName"));
        assertEquals(expectedItem.required("eventMode"), actualItem.required("eventMode"));
        assertEquals(expectedItem.required("status"), actualItem.required("status"));
        assertTrue(actualItem.required("revision").isTextual(), "revision must serialize as JSON string");
        assertEquals(expectedItem.required("revision"), actualItem.required("revision"));
        assertEquals(expectedItem.required("sourceType"), actualItem.required("sourceType"));
        assertEquals(expectedItem.required("protocol"), actualItem.required("protocol"));
        assertEquals(expectedItem.required("deviceId"), actualItem.required("deviceId"));
        assertEquals(expectedItem.required("channelId"), actualItem.required("channelId"));
        assertEquals(expectedItem.required("deviceName"), actualItem.required("deviceName"));
        assertEquals(expectedItem.required("channelName"), actualItem.required("channelName"));
        assertEquals(LOCKED_SKEY1, actualItem.required("sourceKey").textValue());
        assertEquals(expectedItem.required("sourceKey"), actualItem.required("sourceKey"));
        assertEquals(expectedItem.required("originalType"), actualItem.required("originalType"));

        // 64-bit integer timestamps & durationMs
        for (String tsField : List.of("occurredTime", "receivedTime", "updatedTime", "lastObservedTime", "endedTime", "durationMs")) {
            assertTrue(actualItem.required(tsField).isIntegralNumber(), tsField + " must serialize as JSON integer");
            assertEquals(expectedItem.required(tsField), actualItem.required(tsField), tsField);
        }
        assertEquals(
            actualItem.required("endedTime").longValue() - actualItem.required("occurredTime").longValue(),
            actualItem.required("durationMs").longValue());
        assertEquals(expectedItem.required("timeSource"), actualItem.required("timeSource"));

        // Explicit JSON null for nullable fields
        assertTrue(actualItem.has("description") && actualItem.get("description").isNull());
        assertTrue(actualItem.has("sourceLevel") && actualItem.get("sourceLevel").isNull());
    }

    private static Object withControllerAdvice(Object target) {
        var factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        return factory.getProxy();
    }

    private static Set<String> fieldNames(JsonNode obj) {
        Set<String> names = new TreeSet<>();
        Iterator<String> it = obj.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return names;
    }
}
