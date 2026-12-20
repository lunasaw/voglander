package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.OnvifCredentialManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifNetworkSettingsManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore.RegistrationRow;
import io.github.lunasaw.voglander.repository.onvif.OnvifNetworkSettingsStore;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.web.api.auth.AuthController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.medianode.assembler.MediaNodeWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ResourcesConfig;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** Apifox v4 ONVIF workflows. The SDK, camera, media server and persistence are in-memory peers. */
class OnvifWorkflowContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NODE = "zlm-product";
    private static final URI CAMERA = URI.create("http://127.0.0.1:19193/onvif/device_service");
    private static final String RTSP = "rtsp://127.0.0.1:18554/synth/";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T12:00:00Z"), ZoneOffset.UTC);
    private final JsonNode cases;
    private final Map<String, String> vars = new HashMap<>();
    private final Set<String> calls = new HashSet<>();
    private final Map<String, UserDTO> sessions = new HashMap<>();
    private final Map<String, RegistrationRow> cameras = new HashMap<>();
    private final Map<String, OnvifCredentialManager.SealedRule> rules = new HashMap<>();
    private final Map<String, OnvifCredentialManager.Trust> trust = new HashMap<>();
    private final Map<Long, MediaNodeDTO> nodes = new HashMap<>();
    private final Map<String, String> previews = new HashMap<>();
    private final Map<String, String> assets = new HashMap<>();
    private final OnvifNetworkSettingsStore settings = mock(OnvifNetworkSettingsStore.class);
    private final OnvifDeviceStore store = mock(OnvifDeviceStore.class);
    private final MediaNodeManager mediaNodes = mock(MediaNodeManager.class);
    private final OnvifCredentialManager secrets = mock(OnvifCredentialManager.class);
    private final AuthService auth = mock(AuthService.class);
    private final OnvifClient sdk = mock(OnvifClient.class);

    OnvifWorkflowContractTest() throws Exception {
        Path file = Path.of("scripts/backend-regression/onvif-287.json");
        byte[] bytes = Files.readAllBytes(Files.exists(file) ? file : Path.of("..").resolve(file));
        assertEquals("f9fcdb305f7d16638abbdf172f50a0792deda9cd6703824dc0f0f82a8807d116",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        cases = JSON.readTree(bytes).required("cases");
        for (String key : List.of("qaCameraPassword", "qaPassword", "mockNode"))
            vars.put(key, UUID.randomUUID().toString());
        configureAccounts();
        configureStorage();
        configureDevice();
    }

    private void configureAccounts() {
        var admin = new UserDTO();
        admin.setUsername("admin");
        admin.setId(1L);
        admin.setStatus(1);
        admin.setPermissions(List.of("Media:Onvif:List", "Media:Onvif:Operate"));
        when(auth.login(any())).thenAnswer(i -> {
            String token = UUID.randomUUID().toString();
            sessions.put(token, admin);
            return token;
        });
        when(auth.getUserByToken(anyString())).thenAnswer(i -> sessions.get(i.getArgument(0, String.class)));
        doAnswer(i -> {
            assertNotNull(sessions.remove(i.getArgument(0, String.class)));
            return null;
        }).when(auth).logout(anyString());
        when(mediaNodes.getEnabledNodes()).thenAnswer(i -> List.copyOf(nodes.values()));
        when(mediaNodes.getDTOByServerId(anyString())).thenAnswer(i ->
            nodes.values().stream().filter(n -> n.getServerId().equals(i.getArgument(0))).findFirst().orElse(null));
        when(mediaNodes.createMediaNode(any())).thenAnswer(i -> {
            MediaNodeDTO node = i.getArgument(0);
            node.setId(1L);
            assertNull(nodes.put(node.getId(), node));
            return node.getId();
        });
        when(mediaNodes.deleteMediaNodeById(anyLong())).thenAnswer(i -> nodes.remove(i.getArgument(0, Long.class)) != null);
    }

    private void configureStorage() {
        var policy = new AtomicReference<OnvifNetworkSettingsStore.Value>();
        when(settings.read()).thenAnswer(i -> Optional.ofNullable(policy.get()));
        when(settings.save(anyList(), anyBoolean(), anyLong())).thenAnswer(i -> {
            long previous = policy.get() == null ? 0L : policy.get().version();
            if (previous != i.getArgument(2, Long.class)) return Optional.empty();
            policy.set(new OnvifNetworkSettingsStore.Value(i.getArgument(0), i.getArgument(1), previous + 1, CLOCK.instant()));
            return Optional.of(policy.get());
        });
        when(store.find(anyString(), anyString())).thenAnswer(i -> cameras.values().stream()
            .filter(r -> r.serverId().equals(i.getArgument(0)) && r.endpoint().equals(i.getArgument(1))).findFirst().orElse(null));
        when(store.get(anyString())).thenAnswer(i -> cameras.get(i.getArgument(0, String.class)));
        when(store.list()).thenAnswer(i -> List.copyOf(cameras.values()));
        doAnswer(i -> {
            RegistrationRow row = new RegistrationRow(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3));
            assertNull(cameras.put(row.id(), row));
            return null;
        }).when(store).insertRegistration(anyString(), anyString(), anyString(), anyString());
        when(store.updateRegistration(anyString(), anyString(), anyString(), anyString())).thenAnswer(i -> {
            RegistrationRow row = new RegistrationRow(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3));
            return cameras.replace(row.id(), row) == null ? 0 : 1;
        });
        when(store.deleteRegistration(anyString())).thenAnswer(i -> cameras.remove(i.getArgument(0, String.class)) == null ? 0 : 1);
        doAnswer(i -> {
            assertNull(assets.put(i.getArgument(0), i.getArgument(2)));
            return null;
        }).when(store).insertAsset(anyString(), anyInt(), anyString(), anyString(), anyInt(), anyString(), anyString());
        when(store.updateAsset(anyString(), anyInt(), anyString(), anyString(), anyInt(), anyString(), anyString()))
            .thenAnswer(i -> assets.replace(i.getArgument(0), i.getArgument(2)) == null ? 0 : 1);
        when(store.deleteAsset(anyString(), anyInt())).thenAnswer(i -> assets.remove(i.getArgument(0, String.class)) == null ? 0 : 1);
        when(store.hasTrustTable()).thenReturn(true);
        doAnswer(i -> trust.remove(i.getArgument(0, String.class))).when(store).deleteTrust(anyString());
        when(secrets.rules()).thenAnswer(i -> rules.values().stream().map(OnvifCredentialManager.SealedRule::rule).toList());
        when(secrets.find(anyString())).thenAnswer(i -> Optional.ofNullable(rules.get(i.getArgument(0, String.class))));
        doAnswer(i -> {
            OnvifCredentialManager.SealedRule row = i.getArgument(0);
            assertNotEquals(vars.get("qaCameraPassword"), row.password());
            assertEquals(i.getArgument(1, Boolean.class), rules.put(row.rule().id(), row) == null);
            return null;
        }).when(secrets).save(any(), anyBoolean());
        when(secrets.delete(anyString())).thenAnswer(i -> rules.remove(i.getArgument(0, String.class)) != null);
        when(secrets.trust(anyString(), anyString(), anyString())).thenAnswer(i -> Optional.ofNullable(
            trust.get(i.getArgument(0, String.class))).filter(t -> t.node().equals(i.getArgument(1)) && t.endpoint().equals(i.getArgument(2))));
        doAnswer(i -> {
            OnvifCredentialManager.Trust row = i.getArgument(0);
            trust.put(row.cameraId(), row);
            return null;
        }).when(secrets).replaceTrust(any());
    }

    private void configureDevice() throws Exception {
        var identity = new OnvifClient.DeviceInfo("Voglander Lab", "V4 Synthetic Camera", "1.0", "abc123456789", "SYNTH-1");
        var profiles = List.of(new OnvifClient.Profile("main", "Main", "H264", "640", "360", "15"),
            new OnvifClient.Profile("sub", "Sub", "H264", "320", "180", "10"));
        when(sdk.deviceInformation(eq(CAMERA), any())).thenAnswer(i -> {
            var credentials = i.getArgument(1, OnvifClient.Credentials.class);
            assertNotNull(credentials);
            assertEquals("synthetic", credentials.username());
            assertTrue(vars.get("qaCameraPassword").equals(credentials.password()));
            return identity;
        });
        when(sdk.open(eq(CAMERA), any())).thenReturn(new OnvifClient.CameraSession(sdk, CAMERA, profiles));
        when(sdk.mediaService(eq(CAMERA), any())).thenReturn(CAMERA);
        when(sdk.streamUri(eq(CAMERA), anyString(), any())).thenAnswer(i -> URI.create(RTSP + i.getArgument(1, String.class)));
        when(sdk.services(eq(CAMERA), any())).thenReturn(Map.of(PtzClient.SERVICE, CAMERA));
    }

    private OnvifMedia media(OnvifNetwork network) {
        var media = mock(OnvifMedia.class);
        setField(media, "nodes", mediaNodes);
        setField(media, "network", network);
        when(media.options()).thenCallRealMethod();
        when(media.node(any())).thenCallRealMethod();
        when(media.canDiscover()).thenCallRealMethod();
        when(media.nativeUriEnabled()).thenReturn(true);
        when(media.discover(any())).thenAnswer(i -> {
            if (!network.canDiscover()) return i.callRealMethod();
            media.node(i.getArgument(0));
            return List.of(new OnvifMedia.Discovery("V4 Synthetic Camera", CAMERA.toString(), "SYNTH-1"));
        });
        when(media.defaultUri(any(), eq(CAMERA), any())).thenReturn(URI.create(RTSP + "main?fixture=synthetic"));
        when(media.start(any(), any(), any(), any())).thenAnswer(i -> {
            var camera = i.getArgument(0, OnvifRegistry.Camera.class);
            assertEquals("1", i.getArgument(3));
            String stream = UUID.randomUUID().toString().replace("-", "");
            previews.put(stream, camera.id());
            return new OnvifMedia.Preview(stream, camera.node(), "__defaultVhost__", "onvif-preview", CLOCK.millis() + 300000);
        });
        doAnswer(i -> {
            assertEquals("1", i.getArgument(2));
            previews.remove(i.getArgument(1, String.class), i.getArgument(0, String.class));
            return null;
        }).when(media).stop(any(), any(), any());
        return media;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ResourcesConfig.class, SameUrlDataInterceptor.class, JwtAuthInterceptor.class, GlobalExceptionHandler.class})
    static class Routes {}

    private static Object advised(Object controller) {
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        return proxy.getProxy();
    }

    private void run(String ranges, boolean discover, int... scenarios) {
        var policy = new OnvifNetworkSettings(new OnvifNetworkSettingsManager(settings), ranges, discover);
        var network = new OnvifNetwork(policy);
        var media = media(network);
        var registry = new OnvifRegistry(new OnvifDeviceManager(store, mock(DeviceManager.class)));
        var soap = new OnvifSoap(network);
        setField(soap, "client", sdk);
        var ptz = new OnvifPtz(network);
        setField(ptz, "transport", sdk);
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        var credentials = new OnvifCredentialBook(secrets, network, Base64.getEncoder().encodeToString(key));
        var presence = new OnvifPresence(registry, network, credentials, soap, false);
        setField(presence, "clock", CLOCK);
        var events = new OnvifEventService(network, sdk, CLOCK);
        var recording = new OnvifDeviceRecording(network, registry, media);
        var enrollment = new OnvifEnrollment(network, media, soap, registry, "");
        var lab = new OnvifLab(network, soap, mock(SseEventBus.class), ptz, events, media,
            mock(OnvifLabCloudRecorder.class), NODE, "", "", "");
        var node = new MediaNodeController();
        setField(node, "mediaNodeManager", mediaNodes);
        setField(node, "mediaNodeWebAssembler", new MediaNodeWebAssembler());
        var login = new AuthController();
        setField(login, "authService", auth);
        var controllers = List.of(advised(login), advised(node), new OnvifNetworkSettingsController(auth, policy), presence,
            new OnvifController(network, registry, media, soap, lab, enrollment),
            new OnvifPtzController(registry, ptz), new OnvifDeviceRecordingController(recording),
            new OnvifEventController(registry, events),
            new OnvifCredentialDiscovery(credentials, media, network, registry, enrollment, soap),
            new OnvifLabDeviceArchive(lab, recording, media, "", NODE, "", 18554, 11935));
        try {
            new WebApplicationContextRunner().withUserConfiguration(Routes.class).withPropertyValues("token.header=Authorization")
                .withInitializer(ctx -> {
                    var factory = ctx.getBeanFactory();
                    factory.registerSingleton("auth", auth);
                    factory.registerSingleton("redis", mock(RedisCache.class));
                    controllers.forEach(c -> factory.registerSingleton(c.getClass().getName(), c));
                }).run(ctx -> {
                    var mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
                    for (int scenario : scenarios) {
                        for (JsonNode step : cases.required(Integer.toString(scenario))) requestStep(mvc, scenario, step);
                        assertTrue(sessions.isEmpty());
                        assertTrue(nodes.isEmpty() && cameras.isEmpty() && assets.isEmpty());
                        assertTrue(previews.isEmpty() && rules.isEmpty() && trust.isEmpty());
                    }
                });
        } finally {
            enrollment.close();
            lab.shutdown();
        }
    }

    private String expand(String template) {
        for (var value : vars.entrySet()) template = template.replace("{{" + value.getKey() + "}}", value.getValue());
        assertFalse(template.contains("{{"), "Missing Apifox variable");
        return template;
    }

    private void requestStep(MockMvc mvc, int scenario, JsonNode step) throws Exception {
        int n = step.get("step").asInt();
        String id = scenario + "." + n;
        String route = step.get("route").asText();
        String method = route.split(" ")[0];
        URI uri = URI.create(expand(step.get("path").asText()));
        var request = request(HttpMethod.valueOf(method), uri).servletPath(uri.getPath());
        if (step.has("auth")) request.header("Authorization", "Bearer " + expand("{{qaToken}}"));
        if (step.has("body")) request.contentType("application/json").content(expand(step.get("body").asText()));
        if (step.has("contentType")) request.contentType(step.get("contentType").asText());
        var result = mvc.perform(request).andReturn();
        assertInstanceOf(HandlerMethod.class, result.getHandler(), id);
        assertEquals(route, method + " " + result.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE), id);
        var response = result.getResponse();
        assertEquals(step.get("http").intValue(), response.getStatus(), id + " " + route);
        assertTrue(calls.add(id));
        if (step.has("noStore")) assertTrue(response.getHeader("Cache-Control").contains("no-store"), id);
        var body = JSON.readTree(response.getContentAsByteArray());
        assertTrue(response.getContentType().startsWith("application/json"));
        assertEquals(step.required("code"), body.required("code"), id);
        if (step.has("msg")) assertEquals(step.get("msg"), body.required("msg"), id);
        if (step.has("noData") || step.get("code").asInt() != 0) assertFalse(body.has("data"), id);
        assertFalse(body.toString().contains(vars.get("qaCameraPassword")) || body.toString().contains("sealed_password"), id);
        if (step.get("code").asInt() != 0) {
            assertFalse(body.required("msg").asText().isBlank(), id);
            return;
        }
        var data = body.path("data");
        if (step.has("expected")) {
            step.get("expected").fields().forEachRemaining(e -> assertEquals(e.getValue(), data.required(e.getKey()), id));
            if (data.path("version").asLong() > 0) assertEquals(CLOCK.instant(), Instant.parse(data.required("updatedAt").asText()));
        }
        switch (route) {
            case "POST /auth/login" -> {
                String token = data.required("accessToken").asText();
                assertTrue(sessions.containsKey(token));
                vars.put("qaToken", token);
            }
            case "POST /auth/logout" -> {
                vars.remove("qaToken");
                assertTrue(sessions.isEmpty());
            }
            case "POST /api/v1/mediaNode/insert" -> {
                assertTrue(data.asLong() > 0);
                vars.put("onNode", data.asText());
            }
            case "GET /api/v1/onvif/nodes" -> {
                assertTrue(data.isArray());
                assertEquals(nodes.size(), data.size());
                if (!nodes.isEmpty()) {
                    assertEquals(NODE, data.at("/0/id").asText());
                    assertEquals("V4 isolated ZLM", data.at("/0/name").asText());
                }
            }
            case "GET /api/v1/onvif/devices" -> {
                assertTrue(data.isArray());
                assertEquals(cameras.size(), data.size());
                if (!cameras.isEmpty()) assertEquals(vars.get("onCam"), data.at("/0/id").asText());
            }
            case "GET /api/v1/onvif/credential-discovery/rules" -> {
                assertTrue(data.required("items").isArray());
                assertEquals(rules.size(), data.required("items").size());
                if (!rules.isEmpty()) assertEquals(vars.get("onRule"), data.at("/items/0/id").asText());
            }
            case "GET /api/v1/onvif/lab/server" -> assertFalse(data.required("running").asBoolean());
            case "GET /api/v1/onvif/state" -> {
                assertTrue(data.required("credentialManagement").asBoolean());
                if (scenario == 9147926) assertFalse(data.required("discovery").asBoolean());
                if (scenario == 9148025) assertTrue(data.get("enabled").asBoolean() && data.get("discovery").asBoolean()
                    && data.get("nativeUri").asBoolean());
            }
            case "POST /api/v1/onvif/devices", "GET /api/v1/onvif/devices/{id}", "PUT /api/v1/onvif/devices/{id}" ->
                camera(data, scenario == 9148026 && n >= 9 ? "V4 Edited" : "V4 Camera", n == 5);
            default -> checkScenario(scenario, n, data);
        }
    }

    private void camera(JsonNode camera, String name, boolean first) {
        String id = camera.required("id").asText();
        assertDoesNotThrow(() -> UUID.fromString(id));
        if (first) vars.put("onCam", id);
        assertEquals(vars.get("onCam"), id);
        assertEquals(CAMERA.toString(), camera.required("address").asText());
        assertEquals(NODE, camera.required("node").asText());
        assertEquals(name, camera.required("name").asText());
        assertTrue(assets.containsValue(name));
    }

    private void checkScenario(int scenario, int step, JsonNode data) {
        if (scenario == 9148025) switch (step) {
            case 6 -> {
                assertEquals(1, data.size());
                assertEquals(CAMERA.toString(), data.at("/0/address").asText());
                assertEquals("SYNTH-1", data.at("/0/hardware").asText());
            }
            case 7 -> {
                assertTrue(data.required("id").asText().matches("[0-9a-f]{32}"));
                vars.put("onRule", data.get("id").asText());
                assertEquals("voglander lab", data.required("manufacturer").asText());
            }
            case 8 -> {
                assertEquals(vars.get("onRule"), data.required("id").asText());
                assertEquals("V4 Edited", data.required("label").asText());
            }
            case 10 -> {
                assertEquals("pending", data.at("/0/state").asText());
                assertTrue(data.at("/0/info").isNull() && data.at("/0/rule").isNull());
                assertTrue(trust.isEmpty());
            }
            case 11 -> {
                camera(data.required("camera"), "V4 Camera", true);
                assertEquals("Voglander Lab", data.at("/info/manufacturer").asText());
                vars.put("onSerial", data.at("/info/serial").asText());
                assertTrue(vars.get("onSerial").matches("[0-9a-f]{12}"));
            }
            case 12 -> {
                assertEquals("verified", data.at("/0/state").asText());
                assertEquals("V4 Edited", data.at("/0/rule").asText());
                assertEquals(vars.get("onSerial"), data.at("/0/info/serial").asText());
                assertEquals("main", data.at("/0/info/profiles/0/token").asText());
                assertEquals("sub", data.at("/0/info/profiles/1/token").asText());
            }
            case 13 -> online(data);
        }
        if (scenario == 9148026) switch (step) {
            case 11 -> assertEquals("unknown", data.required("state").asText());
            case 12, 13 -> online(data);
            case 14 -> {
                assertEquals("V4 Synthetic Camera", data.required("model").asText());
                assertEquals("Voglander Lab", data.required("manufacturer").asText());
                assertEquals("1.0", data.required("firmware").asText());
                assertEquals("main", data.at("/profiles/0/token").asText());
                assertEquals("sub", data.at("/profiles/1/token").asText());
                assertEquals(2, data.required("profiles").size());
            }
            case 15, 16 -> {
                assertEquals(RTSP + (step == 15 ? "sub" : "main"), data.required("address").asText());
                assertEquals(step == 16, data.required("parametersHidden").asBoolean());
                assertFalse(data.toString().contains("fixture="));
            }
            case 17 -> {
                String stream = data.required("stream").asText();
                assertTrue(stream.matches("[0-9a-f]{32}"));
                assertEquals("onvif-preview", data.required("app").asText());
                assertEquals(vars.get("onCam"), previews.get(stream));
                assertEquals(CLOCK.millis() + 300000, data.required("expiresAt").asLong());
                vars.put("onStream", stream);
            }
            case 18, 19 -> assertTrue(previews.isEmpty());
        }
        if (scenario == 9148027) switch (step) {
            case 7, 13, 15 -> {
                assertEquals("IDLE", data.required("panTiltState").asText());
                assertEquals("IDLE", data.required("zoomState").asText());
                assertEquals(step == 13 ? .25 : 0.0, data.at("/position/pan").doubleValue());
                assertEquals(step == 13 ? -.25 : 0.0, data.at("/position/tilt").doubleValue());
                assertEquals(step == 13 ? .5 : 0.0, data.at("/position/zoom").doubleValue());
            }
            case 8, 17 -> assertTrue(data.isArray() && data.isEmpty());
            case 9 -> vars.put("onPreset", data.required("token").asText());
            case 10 -> {
                assertEquals(1, data.size());
                assertEquals("Home", data.at("/0/name").asText());
                assertEquals(vars.get("onPreset"), data.at("/0/token").asText());
            }
        }
    }

    private static void online(JsonNode data) {
        assertEquals("online", data.required("state").asText());
        assertEquals(0, data.required("failedProbes").intValue());
        assertEquals(CLOCK.millis(), data.required("checkedAt").longValue());
        assertEquals(data.get("checkedAt"), data.required("lastSeenAt"));
        assertFalse(data.required("monitoring").asBoolean());
    }

    @Test
    void rejectMissingCameraInvalidInputAndUnavailableLab() {
        run("", false, 9147920, 9147921, 9147922, 9147923, 9147924, 9147925, 9147926);
        verifyNoInteractions(sdk);
        assertEquals(74, calls.size());
    }

    @Test
    void saveNetworkPolicyRejectStaleVersionAndReadAfterRecreation() {
        run("10.77.0.0/24", false, 9147968, 9147969);
        run("10.77.0.0/24", false, 9147979, 9147987, 9147989);
        assertEquals(50, calls.size());
    }

    @Test
    void networkPolicyWithoutDeploymentCeilingStillRejectsPublicRanges() {
        run("", false, 9147993);
        assertEquals(8, calls.size());
    }

    @Test
    void discoverApproveReuseTrustedRuleAndCleanUp() {
        run("127.0.0.1/32", true, 9148025);
        assertEquals(21, calls.size());
    }

    @Test
    void registerEditProbeAndReleasePreviewTwice() {
        run("127.0.0.1/32", true, 9148026);
        assertEquals(25, calls.size());
    }

    @Test
    void moveStopRecallAndRemovePreset() {
        var position = new AtomicReference<>(new PtzClient.Vector(0.0, 0.0, 0.0));
        Map<String, PtzClient.Preset> presets = new HashMap<>();
        try (var clients = mockConstruction(PtzClient.class, (client, context) -> {
            when(client.status(eq("main"), any())).thenAnswer(i ->
                new PtzClient.Status(position.get(), "IDLE", "IDLE", CLOCK.instant().toString()));
            when(client.presets(eq("main"), any())).thenAnswer(i -> List.copyOf(presets.values()));
            when(client.setPreset(eq("main"), anyString(), isNull(), any())).thenAnswer(i -> {
                String token = "preset-" + UUID.randomUUID();
                presets.put(token, new PtzClient.Preset(token, i.getArgument(1), position.get()));
                return token;
            });
            doAnswer(i -> {
                position.set(i.getArgument(1));
                return null;
            }).when(client).absoluteMove(eq("main"), any(), any());
            doAnswer(i -> {
                position.set(presets.get(i.getArgument(1, String.class)).position());
                return null;
            }).when(client).gotoPreset(eq("main"), anyString(), any());
            doAnswer(i -> presets.remove(i.getArgument(1, String.class))).when(client).removePreset(eq("main"), anyString(), any());
        })) {
            run("127.0.0.1/32", true, 9148027);
            assertEquals(11, clients.constructed().size());
            assertTrue(presets.isEmpty());
        }
        assertEquals(23, calls.size());
    }
}
