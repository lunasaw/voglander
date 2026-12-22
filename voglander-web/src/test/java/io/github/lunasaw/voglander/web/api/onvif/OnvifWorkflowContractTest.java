package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.RecordingClient;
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
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.web.api.live.controller.CloudRecordingController;
import io.github.lunasaw.voglander.web.api.auth.AuthController;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.medianode.assembler.MediaNodeWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.config.ResourcesConfig;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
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
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Apifox v4 ONVIF workflows. The SDK, camera, media server and persistence are in-memory peers. */
class OnvifWorkflowContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NODE = "zlm-product";
    private static final URI CAMERA = URI.create("http://127.0.0.1:19193/onvif/device_service");
    private static final String RTSP = "rtsp://127.0.0.1:18554/synth/";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T12:00:00Z"), ZoneOffset.UTC);
    private final JsonNode cases;
    private final SseEventBus sse = mock(SseEventBus.class);
    private final List<Process> children = new ArrayList<>();
    private Path labRoot;
    private String simulator = "";
    private URI replay = URI.create(RTSP + "archive");
    private Path recordingFile;
    private CloudRecordingService archive;
    private final Set<String> recording = new HashSet<>();
    private JsonNode segment;
    private JsonNode notices;
    private long expiry;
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
        assertEquals("926e14539022e03ad0852695fbe464f549e658db6f63e751234cf186ef4e93c7",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        cases = JSON.readTree(bytes).required("cases");
        for (String key : List.of("qaCameraPassword", "qaPassword", "mockNode"))
            vars.put(key, UUID.randomUUID().toString());
        vars.put("onFrom", CLOCK.instant().minusSeconds(120).toString());
        vars.put("onTo", CLOCK.instant().plusSeconds(120).toString());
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
            if (labRoot != null && credentials == null)
                return new OnvifClient.DeviceInfo(identity.manufacturer(), "ONVIF synthetic test camera",
                    identity.firmware(), identity.serial(), identity.hardware());
            assertNotNull(credentials);
            assertEquals("synthetic", credentials.username());
            assertTrue(vars.get("qaCameraPassword").equals(credentials.password()));
            return identity;
        });
        when(sdk.open(eq(CAMERA), any())).thenReturn(new OnvifClient.CameraSession(sdk, CAMERA, profiles));
        when(sdk.mediaService(eq(CAMERA), any())).thenReturn(CAMERA);
        when(sdk.streamUri(eq(CAMERA), anyString(), any())).thenAnswer(i -> URI.create(RTSP + i.getArgument(1, String.class)));
        when(sdk.services(eq(CAMERA), any())).thenReturn(Map.of(PtzClient.SERVICE, CAMERA, EventClient.SERVICE, CAMERA,
            RecordingClient.RECORDING_SERVICE, CAMERA, RecordingClient.SEARCH_SERVICE, CAMERA, RecordingClient.REPLAY_SERVICE, CAMERA));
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
        when(media.labArchiveOnline(eq(NODE), anyString(), anyString())).thenReturn(true);
        return media;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ResourcesConfig.class, SameUrlDataInterceptor.class, JwtAuthInterceptor.class, GlobalExceptionHandler.class})
    static class Routes implements WebMvcConfigurer {
        @Override
        public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
            for (var converter : converters) {
                if (converter instanceof MappingJackson2HttpMessageConverter jackson)
                    jackson.getObjectMapper().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
            }
        }
    }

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
        setField(recording, "client", sdk);
        var beans = new DefaultListableBeanFactory();
        if (archive != null) beans.registerSingleton("archive", archive);
        var provider = beans.getBeanProvider(CloudRecordingService.class);
        var cloud = new OnvifLabCloudRecorder(provider);
        var enrollment = new OnvifEnrollment(network, media, soap, registry, "");
        var lab = new OnvifLab(network, soap, sse, ptz, events, media,
            cloud, NODE, simulator, RTSP + "main", RTSP + "sub");
        var labArchive = new OnvifLabDeviceArchive(lab, recording, media, simulator, NODE,
            labRoot == null ? "" : labRoot.toString(), 18554, 11935);
        var node = new MediaNodeController();
        setField(node, "mediaNodeManager", mediaNodes);
        setField(node, "mediaNodeWebAssembler", new MediaNodeWebAssembler());
        var login = new AuthController();
        setField(login, "authService", auth);
        var controllers = new ArrayList<>(List.of(advised(login), advised(node), new OnvifNetworkSettingsController(auth, policy), presence,
            new OnvifController(network, registry, media, soap, lab, enrollment),
            new OnvifPtzController(registry, ptz), new OnvifDeviceRecordingController(recording),
            new OnvifEventController(registry, events),
            new OnvifCredentialDiscovery(credentials, media, network, registry, enrollment, soap),
            labArchive, new OnvifLabCloudRecordingController(lab, cloud), new OnvifCloudRecordingController(registry, network, soap, provider)));
        if (archive != null) controllers.add(new CloudRecordingController(archive));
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
                        for (JsonNode step : cases.required(Integer.toString(scenario))) {
                            requestStep(mvc, scenario, step);
                            if (step.get("route").asText().equals("DELETE /api/v1/onvif/lab/server")) labArchive.expire();
                        }
                        assertTrue(sessions.isEmpty());
                        assertTrue(nodes.isEmpty() && cameras.isEmpty() && assets.isEmpty());
                        assertTrue(previews.isEmpty() && rules.isEmpty() && trust.isEmpty());
                    }
                });
        } finally {
            labArchive.cleanup();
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
        if (route.equals("GET /api/v1/cloud-recordings/file/{key}")) {
            byte[] bytes = response.getContentAsByteArray();
            if (response.getStatus() == 404) {
                assertEquals(0, bytes.length);
                return;
            }
            assertEquals("video/mp4", response.getContentType());
            assertEquals("no-referrer", response.getHeader("Referrer-Policy"));
            assertEquals(segment.required("bytes").asLong(), bytes.length);
            assertEquals(Integer.toString(bytes.length), response.getHeader("Content-Length"));
            assertEquals("ftyp", new String(bytes, 4, 4, StandardCharsets.US_ASCII));
            return;
        }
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
            case "POST /api/v1/onvif/lab/server", "GET /api/v1/onvif/lab/server" -> {
                boolean active = scenario >= 9148031 && (n == 6 || n == 7);
                assertEquals(labRoot != null, data.required("configured").booleanValue());
                assertEquals(active, data.required("running").booleanValue());
                assertEquals(active, data.required("owned").booleanValue());
                if (active) {
                    assertEquals(CAMERA.toString(), data.required("endpoint").asText());
                    vars.put("onLab", data.get("endpoint").asText());
                } else assertTrue(data.required("endpoint").isNull());
            }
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
        if (scenario == 9148028 && step >= 7 && step <= 15) checkEvents(step, data);
        if (scenario == 9148029 && step >= 7 && step <= 18) checkArchive(step, data);
        if (scenario == 9148033 && step >= 8 && step <= 19) checkArchive(step - 1, data);
        if (scenario == 9148030 && step >= 7 && step <= 17) checkCloud(step, data);
        if (scenario == 9148032 && step >= 8 && step <= 17) checkCloud(step <= 15 ? step - 1 : step, data);
        if (scenario == 9148031) switch (step) {
            case 8 -> {
                assertEquals("ONVIF synthetic test camera", data.required("model").asText());
                assertEquals(2, data.required("profiles").intValue());
                assertEquals("Main", data.required("selected").asText());
                assertTrue(data.required("streamResolved").booleanValue());
            }
            case 9 -> {
                assertTrue(data.required("ptzMovementAndStop").booleanValue());
                assertTrue(data.required("presetLifecycle").booleanValue());
                assertTrue(data.required("pullPointLifecycle").booleanValue());
            }
            case 10 -> preview(data);
            case 11 -> assertTrue(previews.isEmpty());
        }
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

    private MockedConstruction<PtzClient> ptzPeer(Map<String, PtzClient.Preset> presets) {
        var position = new AtomicReference<>(new PtzClient.Vector(0.0, 0.0, 0.0));
        return mockConstruction(PtzClient.class, (client, context) -> {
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
        });
    }

    @Test
    void moveStopRecallAndRemovePreset() {
        Map<String, PtzClient.Preset> presets = new HashMap<>();
        try (var clients = ptzPeer(presets)) {
            run("127.0.0.1/32", true, 9148027);
            assertEquals(11, clients.constructed().size());
            assertTrue(presets.isEmpty());
        }
        assertEquals(23, calls.size());
    }

    private void preview(JsonNode data) {
        var stream = data.required("stream").asText();
        assertTrue(stream.matches("[0-9a-f]{32}"));
        assertTrue(previews.containsKey(stream));
        assertEquals(NODE, data.required("node").asText());
        assertEquals("onvif-preview", data.required("app").asText());
        assertEquals("__defaultVhost__", data.required("vhost").asText());
        assertEquals(CLOCK.millis() + 300000, data.required("expiresAt").longValue());
        vars.put("onStream", stream);
    }

    private MockedConstruction<EventClient> eventsPeer() {
        return mockConstruction(EventClient.class, (client, context) -> {
            var start = CLOCK.instant();
            var lease = new EventClient.Subscription(CAMERA, start.toString(), start.plusSeconds(60).toString());
            when(client.subscribe(any(), any())).thenReturn(lease);
            var batch = List.of("true", "false").stream().map(value -> new EventClient.Notification(
                "tns1:RuleEngine/CellMotionDetector/Motion", start.toString(), Map.of("IsMotion", value))).toList();
            when(client.pull(eq(lease), any(), anyInt(), any()))
                .thenReturn(new EventClient.PullResult(lease.currentTime(), lease.terminationTime(), batch));
            when(client.renew(eq(lease), any(), any())).thenReturn(
                new EventClient.Subscription(CAMERA, start.toString(), start.plusSeconds(120).toString()));
        });
    }

    private void checkEvents(int step, JsonNode data) {
        assertEquals(step == 7 ? "IDLE" : step >= 14 ? "CLOSED" : "ACTIVE", data.required("status").asText());
        long until = data.required("expiresAt").longValue();
        if (step == 7 || step >= 14) assertEquals(0L, until);
        else {
            assertTrue(until > CLOCK.millis());
            if (step == 12) assertTrue(until > expiry);
            else if (step != 8) assertEquals(expiry, until);
            expiry = until;
        }
        if (step < 11) assertTrue(data.required("notices").isEmpty());
        if (step == 11) {
            notices = data.required("notices");
            assertEquals(2, notices.size());
            assertEquals(2L, notices.at("/0/sequence").longValue());
            assertEquals(1L, notices.at("/1/sequence").longValue());
            assertEquals("false", notices.at("/0/data/IsMotion").asText());
            assertEquals("true", notices.at("/1/data/IsMotion").asText());
            for (var notice : notices) {
                assertEquals(data.get("lastPulledAt"), notice.required("receivedAt"));
                assertEquals("tns1:RuleEngine/CellMotionDetector/Motion", notice.required("topic").asText());
                assertEquals(CLOCK.instant(), Instant.parse(notice.required("sourceUtc").asText()));
            }
        }
        if (step > 11) assertEquals(notices, data.required("notices"));
    }

    @Test
    void pullPointRenewKeepNoticeOrderAndRelease() throws Exception {
        try (var devices = eventsPeer()) {
            run("127.0.0.1/32", true, 9148028);
            assertEquals(1, devices.constructed().size());
            verify(devices.constructed().get(0)).unsubscribe(any(), any());
        }
        assertEquals(22, calls.size());
    }

    private MockedConstruction<RecordingClient> archivePeer() {
        var state = new AtomicReference<>("Idle");
        var coverage = new ArrayList<RecordingClient.Coverage>();
        String job = "lab-record-job";
        String token = "lab-replay";
        return mockConstruction(RecordingClient.class, (client, context) -> {
            when(client.jobs(any())).thenAnswer(i -> List.of(new RecordingClient.Job(job, token, state.get())));
            when(client.jobState(eq(job), any())).thenAnswer(i -> new RecordingClient.JobState(token, state.get()));
            doAnswer(i -> {
                String mode = i.getArgument(1, RecordingClient.Mode.class).name();
                if ("Idle".equals(mode) && "Active".equals(state.get())) {
                    coverage.add(new RecordingClient.Coverage(token, "Read-only archive", CLOCK.instant().minusSeconds(2),
                        CLOCK.instant(), "Stopped"));
                    if (recordingFile != null) Files.write(recordingFile, new byte[1024]);
                }
                state.set(mode);
                return null;
            }).when(client).setJobMode(eq(job), any(), any());
            when(client.search(any(), any(), any(), any())).thenAnswer(i -> coverage.stream()
                .filter(row -> row.latest().isAfter(i.getArgument(1)) && row.earliest().isBefore(i.getArgument(2))).toList());
            when(client.replayUri(eq(token), any())).thenAnswer(i -> replay);
        });
    }

    private void checkArchive(int step, JsonNode data) {
        switch (step) {
            case 7 -> {
                for (String field : List.of("recording", "search", "replay")) assertTrue(data.required(field).booleanValue());
            }
            case 8 -> {
                assertEquals(1, data.size());
                assertEquals("lab-record-job", data.at("/0/token").asText());
                assertEquals("lab-replay", data.at("/0/recordingToken").asText());
                assertEquals("Idle", data.at("/0/mode").asText());
                vars.put("onJob", data.at("/0/token").asText());
            }
            case 9, 11, 12, 13, 14 -> {
                assertEquals("lab-replay", data.required("recordingToken").asText());
                assertEquals(step == 11 || step == 12 ? "Active" : "Idle", data.required("state").asText());
            }
            case 10 -> assertTrue(data.isArray() && data.isEmpty());
            case 15 -> {
                assertEquals(1, data.size());
                assertEquals("lab-replay", data.at("/0/token").asText());
                assertEquals("Stopped", data.at("/0/status").asText());
                assertEquals("Read-only archive", data.at("/0/content").asText());
                Instant start = Instant.parse(data.at("/0/earliest").asText());
                Instant end = Instant.parse(data.at("/0/latest").asText());
                assertTrue(start.isAfter(Instant.parse(vars.get("onFrom"))) && start.isBefore(end)
                    && end.isBefore(Instant.parse(vars.get("onTo"))));
                vars.put("onRecording", data.at("/0/token").asText());
            }
            case 17 -> preview(data);
            case 18 -> assertTrue(previews.isEmpty());
        }
    }

    @Test
    void deviceRecordingJobSearchAndPlayback() {
        try (var devices = archivePeer()) {
            run("127.0.0.1/32", true, 9148029);
            assertFalse(devices.constructed().isEmpty());
        }
        assertEquals(24, calls.size());
    }

    private void checkCloud(int step, JsonNode data) {
        switch (step) {
            case 7, 8, 9, 10, 11, 12, 13 -> {
                assertTrue(data.required("available").booleanValue());
                assertEquals(step >= 8 && step <= 10, data.required("recording").booleanValue());
                assertEquals("", data.required("reason").asText());
            }
            case 14 -> {
                assertEquals(1, data.size());
                segment = data.get(0);
                assertEquals("2025-01-01T12:00:00Z", segment.required("startedAt").asText());
                assertEquals("2025-01-01T12:00:02Z", segment.required("closedAt").asText());
                assertTrue(segment.required("bytes").asLong() > 1000);
                vars.put("onClip", segment.required("key").asText());
            }
            case 15 -> {
                assertTrue(data.required("complete").booleanValue());
                assertEquals(1, data.required("segments").size());
                assertEquals(segment, data.at("/segments/0"));
                assertTrue(data.required("gaps").isEmpty());
            }
            case 17 -> {
                String ticket = data.required("ticket").asText();
                assertTrue(ticket.matches("[0-9]{10}[.][a-zA-Z0-9_-]{43}"));
                vars.put("onTicket", ticket);
            }
        }
    }

    // Only the recorder transport is substituted. The candidate scans, measures, grants and serves each file.
    private void cloudPeer(Path root) throws Exception {
        var ctor = CloudRecordingService.class.getDeclaredConstructor(Path.class, java.time.ZoneId.class, String.class, int.class);
        archive = spy(BeanUtils.instantiateClass(ctor, root, ZoneOffset.UTC, UUID.randomUUID().toString(), 60));
        doAnswer(i -> recording.contains(i.getArgument(0, String.class))).when(archive).onvifIsRecording(anyString());
        doAnswer(i -> {
            assertTrue(recording.add(i.getArgument(0)));
            return null;
        }).when(archive).startOnvif(anyString(), anyString());
        doAnswer(i -> {
            String stream = i.getArgument(0);
            if (!recording.remove(stream)) return null;
            String app = stream.startsWith("onvif_lab_") ? "onvif-cloud-lab" : "onvif-cloud";
            var file = root.resolve("record").resolve(app).resolve(stream).resolve("2025-01-01/2025-01-01-12-00-00-1.mp4");
            var binary = ByteBuffer.allocate(2048);
            binary.putInt(16).put("ftypisom".getBytes(StandardCharsets.US_ASCII)).putInt(0);
            binary.putInt(36).put("moov".getBytes(StandardCharsets.US_ASCII));
            binary.putInt(28).put("mvhd".getBytes(StandardCharsets.US_ASCII)).put(new byte[12]);
            binary.putInt(1000).putInt(2000);
            Files.createDirectories(file.getParent());
            Files.write(file, binary.array());
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.from(Instant.parse("2025-01-01T12:00:02Z")));
            return null;
        }).when(archive).stopOnvif(anyString());
    }

    @Test
    void cloudArchiveIsolatedByProfileAndTicket(@TempDir Path root) throws Exception {
        cloudPeer(root);
        try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            clock.when(Instant::now).thenReturn(CLOCK.instant());
            run("127.0.0.1/32", true, 9148030);
        }
        verify(archive).startOnvif(anyString(), anyString());
        assertTrue(recording.isEmpty());
        assertEquals(25, calls.size());
    }

    // Never launch a simulator or publisher. Both readiness readers consume only a synthetic process pipe.
    private MockedConstruction<ProcessBuilder> labPeers(Path root) throws Exception {
        labRoot = root;
        simulator = Files.createFile(root.resolve("simulator.stub")).toString();
        var ready = JSON.writeValueAsString(Map.of("event", "ready", "endpoint", CAMERA.toString()));
        return mockConstruction(ProcessBuilder.class, (builder, context) -> {
            var input = context.arguments().get(0);
            List<?> args = input instanceof String[] array ? Arrays.asList(array) : (List<?>) input;
            assertTrue(args.contains(simulator) || args.get(0).equals("ffmpeg"));
            if (args.contains("--record-directory")) {
                Path path = Path.of(args.get(args.indexOf("--record-directory") + 1).toString());
                assertTrue(path.normalize().startsWith(root));
                recordingFile = path.resolve("onvif-device-archive.mp4");
                replay = URI.create(args.get(args.indexOf("--replay-rtsp") + 1).toString());
            }
            var child = mock(Process.class);
            var alive = new java.util.concurrent.atomic.AtomicBoolean(true);
            when(child.getInputStream()).thenReturn(new ByteArrayInputStream(ready.getBytes(StandardCharsets.UTF_8)));
            when(child.inputReader()).thenReturn(new BufferedReader(new StringReader(ready)));
            when(child.isAlive()).thenAnswer(i -> alive.get());
            doAnswer(i -> {
                alive.set(false);
                return null;
            }).when(child).destroy();
            when(child.waitFor(anyLong(), any())).thenAnswer(i -> !alive.get());
            when(builder.environment()).thenReturn(new HashMap<>());
            when(builder.redirectErrorStream(anyBoolean())).thenReturn(builder);
            when(builder.start()).thenAnswer(i -> {
                children.add(child);
                return child;
            });
        });
    }

    private void assertLabStopped(int processes) {
        assertEquals(processes, children.size());
        for (var process : children) {
            assertFalse(process.isAlive());
            verify(process).destroy();
        }
        var events = org.mockito.ArgumentCaptor.forClass(SseEvent.class);
        verify(sse, atLeast(2)).publish(events.capture());
        var trace = events.getAllValues();
        assertEquals("Start", JSON.valueToTree(trace.get(0).getData()).path("step").asText());
        assertEquals("Stop", JSON.valueToTree(trace.get(trace.size() - 1).getData()).path("step").asText());
        for (var event : trace) {
            assertEquals("onviflab.trace", event.getTopic());
            var data = JSON.valueToTree(event.getData());
            assertEquals("1", data.path("actorId").asText());
            assertTrue(data.required("success").booleanValue());
        }
    }

    @Test
    void labOwnershipClientControlPreviewAndStop(@TempDir Path root) throws Exception {
        try (var processes = labPeers(root); var devices = eventsPeer(); var cams = ptzPeer(new HashMap<>())) {
            run("127.0.0.1/32", true, 9148031);
            assertEquals(1, processes.constructed().size());
            assertEquals(1, devices.constructed().size());
            assertFalse(cams.constructed().isEmpty());
        }
        assertLabStopped(1);
        // The two person detection steps are outside this acceptance.
        assertEquals(17, calls.size());
    }

    @Test
    void labCloudArchiveReleaseAndTicket(@TempDir Path root) throws Exception {
        cloudPeer(root);
        try (var processes = labPeers(root); var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            clock.when(Instant::now).thenReturn(CLOCK.instant());
            run("127.0.0.1/32", true, 9148032);
            assertEquals(1, processes.constructed().size());
        }
        verify(archive).startOnvif(anyString(), anyString());
        assertTrue(recording.isEmpty());
        assertLabStopped(1);
        assertEquals(25, calls.size());
    }

    @Test
    void labLocalRecordingPublishPlaybackAndCleanUp(@TempDir Path root) throws Exception {
        try (var processes = labPeers(root); var devices = archivePeer()) {
            run("127.0.0.1/32", true, 9148033);
            assertEquals(3, processes.constructed().size());
            assertFalse(devices.constructed().isEmpty());
        }
        assertLabStopped(3);
        assertNotNull(recordingFile);
        assertFalse(Files.exists(recordingFile.getParent()));
        assertEquals(25, calls.size());
    }
}
