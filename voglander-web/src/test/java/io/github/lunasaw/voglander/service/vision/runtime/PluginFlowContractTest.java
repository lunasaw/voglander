package io.github.lunasaw.voglander.service.vision.runtime;

import static io.github.lunasaw.voglander.service.vision.orchestration.FlowGraphSamples.detail;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.Clock;
import javax.imageio.ImageIO;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.schema.JSONSchema;
import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin;
import io.github.lunasaw.voglander.client.vision.*;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerResponse;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.service.vision.runtime.node.*;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCreateResultDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.*;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Release;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Binding;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager.Execution;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager.Task;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import io.github.lunasaw.voglander.service.vision.flow.*;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler;
import io.github.lunasaw.voglander.service.vision.python.*;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.business.runtime.PythonPluginManagementSettings;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.api.vision.pipeline.PluginFlowController;
import io.github.lunasaw.voglander.web.api.vision.plugin.VisionPluginManagementCapabilityController;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** HTTP through JWT, strict decoding, graph publication, task creation and local instance control.
 * Replace identity storage, device/worker I/O, registry and transaction persistence only. */
class PluginFlowContractTest {
    private static final Set<String> replayed = new java.util.concurrent.ConcurrentSkipListSet<>();

    @org.junit.jupiter.api.AfterAll
    static void reportContracts() {
        org.slf4j.LoggerFactory.getLogger(PluginFlowContractTest.class)
            .info("Apifox VisionPlugins bindings exercised ({}) {}", replayed.size(), replayed);
    }

    private static final String BASE = "/api/v1/vision/plugin-flows/";
    private enum Route {
        Catalog("catalog"), Validate("validate", true), Create("tasks", true), List("tasks"),
        Detail("tasks/{taskId}"), TaskControl("tasks/{taskId}/control", true),
        Instance("instances/{instanceId}"), InstanceControl("instances/{instanceId}/control", true),
        Capability("/api/v1/vision/plugin-management/capabilities");

        final String path;
        final boolean write;
        Route(String path) { this(path, false); }
        Route(String path, boolean write) {
            this.path = path.startsWith("/") ? path : BASE + path;
            this.write = write;
        }
        SharedApifox.Response contract(String name) {
            return SharedApifox.response("page:VisionPlugins:flow" + name, write ? "POST" : "GET", path);
        }
        JSONObject data(String name) { return JSON.parseObject(contract(name).body()).getJSONObject("data"); }
    }

    private final String token = UUID.randomUUID().toString();
    private final UserDTO user = new UserDTO();
    private final AuthService auth = mock(AuthService.class);
    private final PluginFlowEnvironment environment = mock(PluginFlowEnvironment.class);
    private final PythonPluginManagementSettings management = mock(PythonPluginManagementSettings.class);
    private final VisionPluginFlowManager records = mock(VisionPluginFlowManager.class);
    private final BizTaskManager tasks = mock(BizTaskManager.class);
    private final VisionPipelineExecutionManager execution = mock(VisionPipelineExecutionManager.class);
    private final VisionTemplateManager cameras = mock(VisionTemplateManager.class);
    private final PythonRuntimeSupervisor process = mock(PythonRuntimeSupervisor.class);
    private final PythonWorkerTransport transport = mock(PythonWorkerTransport.class);
    private final ImageAssetManager assets = mock(ImageAssetManager.class);
    private final AtomicBoolean ready = new AtomicBoolean(true);
    private final AtomicBoolean installed = new AtomicBoolean(true);
    private final AtomicBoolean startFails = new AtomicBoolean();
    private final Clock clock = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final Map<String, Release> releases = new HashMap<>();
    private final Map<String, BizTaskCreateResultDTO> requests = new HashMap<>();
    private final Map<String, Task> saved = new TreeMap<>(Comparator.reverseOrder());
    private final Map<String, List<Execution>> runs = new HashMap<>();
    private final JSONObject catalog = Route.Catalog.data("Catalog");
    private final JSONObject instance = Route.Instance.data("InstanceRunning");
    private final String worker = instance.getString("instanceId");
    private final PluginPin pin = new PluginPin(instance.getString("pluginId"), worker, instance.getString("version"),
        "a".repeat(64), "py311-cpu", "person-model", "b".repeat(64));
    private final TrustedPlugin trusted = new TrustedPlugin(pin, "c".repeat(64));
    private VisionPluginOperations operations;
    private VisionPythonPluginExecutor executor;
    private TrustedPythonPluginCatalog local;
    private List<VisionNodeExecutor> nodes;
    private MockMvc mvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepare() {
        user.setId(1L);
        user.setStatus(1);
        when(auth.getUserByToken(token)).thenReturn(user);
        when(records.enabled(1)).thenReturn(true);
        when(environment.runtime()).thenReturn(true);
        when(environment.management()).thenReturn(PluginFlowEnvironment.Management.ENABLED);
        when(environment.python()).thenReturn(true);
        when(environment.registered()).thenReturn(catalog.getJSONArray("plugins").toList(JSONObject.class).stream()
            .filter(p -> "PYTHON".equals(p.getString("runtime")))
            .map(p -> new PluginFlowEnvironment.Version(p.getString("pluginId"), p.getString("version"))).toList());
        when(cameras.enabled(1)).thenReturn(true);
        var channels = catalog.getJSONArray("channels").toList(VisionPluginFlowManager.Camera.class);
        when(records.channels()).thenReturn(channels);
        for (var c : channels) {
            when(records.online(c.deviceId(), c.channelId())).thenReturn(true);
            when(cameras.camera(c.deviceId(), c.channelId())).thenReturn(new VisionTemplateManager.Camera(
                c.deviceId(), c.channelId(), c.deviceName(), c.channelName(), true));
        }
        when(process.isReady(pin)).thenAnswer(call -> ready.get());
        doAnswer(call -> {
            if (startFails.get()) throw new IllegalStateException("internal worker details");
            ready.set(true);
            return null;
        }).when(process).start(pin);
        doAnswer(call -> { ready.set(false); return null; }).when(process).stop(pin);
        local = id -> Optional.of(trusted).filter(p -> installed.get() && worker.equals(id));
        var props = new VisionPythonRuntimeProperties();
        props.setEnabled(true);
        executor = new VisionPythonPluginExecutor(transport, process, local, props, clock);
        operations = new VisionPluginOperations(executor, assets, clock);
        nodes = new PluginFlowCompiler().definitions().stream().map(def -> {
            var node = mock(VisionNodeExecutor.class);
            when(node.kind()).thenReturn(def.kind());
            return node;
        }).toList();
        var access = new PluginFlowAccess(records, environment, nodes, operations);
        var releases = new VisionReleaseService(mock(VisionOrchestrationManager.class), Optional.of(local));
        var bindings = new VisionPipelineBindings(null, null, null, releases, cameras);
        var handler = new VisionPipelineTaskHandler(mock(VisionFrameLoop.class), mock(VisionPipelineStateManager.class),
            bindings, execution, Optional.of(access), Optional.of(mock(TransactionTemplate.class)));
        var create = new BizTaskCreateService(new LongTaskHandlerRegistry(List.of(handler)), tasks);
        var pipeline = new VisionPipelineTaskService(bindings, execution, create, cameras, Optional.of(access));
        var service = new PluginFlowTasks(access, records, tasks, Optional.of(pipeline), operations,
            new TransactionTemplate(tx));
        var instances = new PluginFlowInstances(access, records, operations);
        mvc = MockMvcBuilders.standaloneSetup(new PluginFlowController(new AuthenticatedUserResolver(auth),
            Validation.buildDefaultValidatorFactory().getValidator(), access, service, instances),
            new VisionPluginManagementCapabilityController(auth, management, mock(ObjectProvider.class)))
            .addFilters(new RepeatableFilter()).addInterceptors(new JwtAuthInterceptor(auth)).build();
        persistence();
    }

    private void persistence() {
        when(tx.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(records.publish(any(), any())).thenAnswer(call -> {
            Release release = call.getArgument(0);
            assertNull(releases.put(release.releaseId(), release));
            return release;
        });
        when(records.published(eq("1"), anyString())).thenAnswer(call -> releases.get(call.getArgument(1)));
        when(tasks.findCreateResultByIdempotency(eq("USER"), eq("1"), eq("VISION_PIPELINE"), anyString()))
            .thenAnswer(call -> requests.get(call.getArgument(3)));
        when(tasks.create(any(), any())).thenAnswer(call -> {
            var accepted = new BizTaskCreateResultDTO(true, call.getArgument(0), call.getArgument(1));
            assertNull(requests.put(accepted.getAcceptedTask().getIdempotencyKey(), accepted));
            return accepted;
        });
        doAnswer(call -> {
            String id = call.getArgument(0);
            Binding b = call.getArgument(1);
            var release = releases.get(b.release());
            var created = requests.values().stream().filter(a -> id.equals(a.getAcceptedTask().getTaskId()))
                .findFirst().orElseThrow();
            var t = created.getAcceptedTask();
            var first = created.getAcceptedFirstExecution();
            assertNull(saved.put(id, new Task(id, t.getTaskName(), true, t.getState(), t.getVersion(), b,
                release.graph(), release.plan(), call.getArgument(2), call.getArgument(3), "PENDING", 0, null, t.getPayload(), 0)));
            runs.put(id, List.of(new Execution(first.getExecutionId(), 0, first.getState(), null, null, null)));
            return null;
        }).when(execution).bind(any(), any(), any(), any());
        when(records.task(anyString())).thenAnswer(call -> saved.get((String) call.getArgument(0)));
        when(records.batch(any(), anyBoolean())).thenAnswer(call -> {
            String before = call.getArgument(0);
            boolean active = call.getArgument(1);
            return saved.values().stream().filter(t -> before == null || t.taskId().compareTo(before) < 0)
                .filter(t -> !active || !"CANCELLED".equals(t.state())).limit(100).toList();
        });
        when(records.activeCount()).thenAnswer(call -> saved.values().stream().filter(t -> !"CANCELLED".equals(t.state())).count());
        when(records.executions(any())).thenAnswer(call -> runs.getOrDefault(call.getArgument(0), List.of()));
        when(tasks.pause(any())).thenAnswer(call -> transition(call.getArgument(0), "PAUSED"));
        when(tasks.resume(any())).thenAnswer(call -> transition(call.getArgument(0), "RUNNING"));
        when(tasks.cancel(any())).thenAnswer(call -> transition(call.getArgument(0), "CANCELLING"));
    }

    private Object transition(BizTaskCommandDTO command, String state) {
        assertEquals("1", command.getActorId());
        var t = saved.get(command.getTaskId());
        assertEquals(t.version(), command.getExpectedVersion());
        change(t, t.taskId(), state, t.version() + 1);
        return null;
    }

    private void change(Task t, String id, String state, int version) {
        saved.put(id, new Task(id, t.name(), t.designer(), state, version, t.binding(), t.graph(), t.plan(),
            t.deviceName(), t.channelName(), "HEALTHY", 2, null, t.payload(), 1));
    }

    private JSONObject draft(String name) {
        var data = detail(name);
        var body = new JSONObject();
        for (var key : List.of("taskName", "deviceId", "channelId", "intervalSeconds")) {
            body.put(key, data.getJSONObject("task").get(key));
        }
        body.put("graph", data.getJSONObject("graph"));
        return body;
    }

    private JSONObject submission(String name) {
        return JSONObject.of("requestId", UUID.randomUUID().toString(), "task", draft(name));
    }

    private JSONObject send(Route route, String scenario, String id, JSONObject payload) throws Exception {
        var expected = route.contract(scenario);
        var uri = id == null ? route.path : route.path.replace("{taskId}", id).replace("{instanceId}", id);
        MockHttpServletRequestBuilder request = route.write ? post(uri) : get(uri);
        if (!scenario.endsWith("401")) request.header("Authorization", "Bearer " + token);
        if (route.write) request.contentType(MediaType.APPLICATION_JSON).content(JSON.toJSONBytes(payload));
        else if (payload != null) payload.forEach((key, value) -> request.param(key, value.toString()));
        var result = mvc.perform(request).andReturn();
        var response = result.getResponse();
        var actual = JSON.parseObject(response.getContentAsByteArray());
        assertEquals(expected.status(), response.getStatus(), () -> scenario + " " + actual + " " + result.getResolvedException());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        replayed.add("flow" + scenario);
        var sample = JSON.parseObject(expected.body());
        if (expected.status() != 200) {
            assertEquals(sample, actual, scenario);
            return null;
        }
        assertEquals(sample.get("code"), actual.get("code"));
        var data = actual.getJSONObject("data");
        assertNotNull(data);
        assertFalse(data.toJSONString().matches(".*(modelAsset|bundleSha|manifestSha|claimToken|internal worker|profile).*"));
        return data;
    }


    private JSONObject command(String action, String revision) {
        return JSONObject.of("action", action, "confirmed", true, "requestId", UUID.randomUUID().toString(),
            "expectedRevision", revision);
    }

    private JSONObject validInput(Route route) {
        return switch (route) {
            case Validate -> draft("Metric");
            case Create -> submission("Metric");
            case TaskControl -> JSONObject.of("action", "STOP", "expectedVersion", 0);
            case InstanceControl -> command("STOP", instance.getString("revision"));
            default -> null;
        };
    }

    @Test
    void authenticationAndDependencyFailuresUseTheFrozenContractOnEveryRoute() throws Exception {
        for (var route : Route.values()) {
            String id = route.path.contains("{instanceId}") ? worker : "unknown";
            var input = validInput(route);
            send(route, route + "401", id, input);
            user.setId(2L);
            send(route, route + "403", id, input);
            user.setId(1L);
            user.setStatus(0);
            send(route, route + "403", id, input);
            user.setStatus(1);
        }
        verifyNoInteractions(tasks, process);
        doThrow(new DataAccessResourceFailureException("internal identity details")).when(auth).getUserByToken(token);
        send(Route.Catalog, "Catalog503", null, null);
        doReturn(user).when(auth).getUserByToken(token);
        when(records.enabled(1)).thenThrow(new DataAccessResourceFailureException("internal storage details"));
        when(management.read()).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        for (var route : Route.values()) {
            send(route, route + "503", route.path.contains("{instanceId}") ? worker : "unknown", validInput(route));
        }
        verifyNoInteractions(tasks, process);
    }

    @Test
    void rejectsUnregisteredFieldsMalformedVersionsAndMissingResourcesWithoutWrite() throws Exception {
        for (var route : Route.values()) {
            if (route == Route.Capability || route == Route.Catalog) continue;
            var input = route.write ? validInput(route) : new JSONObject();
            input.put("actorId", 1L);
            send(route, route + "400", "unknown", input);
            if (route.path.contains("{")) send(route, route + "404", "unknown", validInput(route));
        }
        send(Route.List, "List400", null, JSONObject.of("version", pin.version()));
        send(Route.List, "List400", null, JSONObject.of("pageSize", 101));
        var bad = submission("Capture");
        bad.getJSONObject("task").put("intervalSeconds", "5");
        send(Route.Create, "Create400", null, bad);
        var unconfirmed = validInput(Route.InstanceControl);
        unconfirmed.put("confirmed", false);
        send(Route.InstanceControl, "InstanceControl400", worker, unconfirmed);
        verifyNoInteractions(tasks, process);
        verify(records, never()).publish(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Capture", "Metric", "Contrast", "Python"})
    void blankDesignValidationCreationIdempotentReplayAndReverseLookup(String name) throws Exception {
        boolean python = name.equals("Python");
        when(environment.python()).thenReturn(python);
        installed.set(python);
        var body = submission(name);
        var draft = body.getJSONObject("task");
        var checked = send(Route.Validate, "Valid" + name, null, draft);
        assertEquals(Route.Validate.data("Valid" + name), checked);
        verifyNoInteractions(tasks);
        verify(records, never()).publish(any(), any());
        var created = send(Route.Create, "Create" + name, null, body);
        assertEquals(Route.Create.data("Create" + name).keySet(), created.keySet());
        String id = created.getString("taskId");
        assertTrue(id.startsWith("btask_vp_"));
        assertEquals(saved.get(id).binding().release(), created.getString("releaseId"));
        assertEquals(runs.get(id).get(0).id(), created.getString("executionId"));
        var queued = send(Route.Detail, "DetailQueued", id, null);
        assertEquals(detail("Queued").getJSONObject("task").get("state"), queued.getJSONObject("task").get("state"));
        assertTrue(queued.getJSONArray("records").isEmpty());
        assertEquals(created.get("executionId"), queued.get("selectedExecutionId"));
        assertEquals(queued.getJSONObject("task"), send(Route.List, "ListQueued", null, null)
            .getJSONArray("items").getJSONObject(0));
        change(saved.get(id), id, "RUNNING", 2);
        var read = send(Route.Detail, "Detail" + name, id, JSONObject.of("executionId", created.get("executionId")));
        assertEquals(draft.get("graph"), read.get("graph"));
        var item = read.getJSONObject("task");
        var expected = detail(name).getJSONObject("task");
        for (var key : List.of("taskName", "deviceId", "channelId", "deviceName", "channelName", "source", "actions",
                "plugins", "intervalSeconds", "health", "state", "frameCount")) assertEquals(expected.get(key), item.get(key), key);
        var plugin = item.getJSONArray("plugins").getJSONObject(item.getJSONArray("plugins").size() - 1);
        var filter = JSONObject.of("keyword", item.get("taskName"), "pluginId", plugin.get("pluginId"),
            "version", plugin.get("version"));
        assertEquals(item, send(Route.List, "List" + name, null, filter).getJSONArray("items").getJSONObject(0));
        filter.put("version", "unpublished");
        assertEquals(Route.List.data("ListEmpty"), send(Route.List, "ListEmpty", null, filter));
        send(Route.Detail, "Detail404", id, JSONObject.of("executionId", UUID.randomUUID().toString()));
        when(environment.runtime()).thenReturn(false);
        assertEquals(created, send(Route.Create, "Create" + name, null, body));
        draft.put("taskName", expected.getString("taskName") + "2");
        send(Route.Create, "Create409", null, body);
        assertEquals(1, releases.size());
        assertEquals(1, saved.size());
        verify(execution, times(1)).bind(any(), any(), any(), any());
        verifyNoInteractions(transport);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Catalog", "CatalogOff", "CatalogEmpty", "CatalogBuiltin"})
    void directoryUsesActualInstalledVersionsAndOnlineChannels(String scenario) throws Exception {
        if (scenario.equals("CatalogOff")) when(environment.runtime()).thenReturn(false);
        if (scenario.equals("CatalogBuiltin")) when(environment.python()).thenReturn(false);
        if (scenario.equals("CatalogEmpty")) when(records.channels()).thenReturn(List.of());
        var expected = Route.Catalog.data(scenario);
        var actual = send(Route.Catalog, scenario, null, null);
        for (var key : List.of("creationEnabled", "reason", "channels")) assertEquals(expected.get(key), actual.get(key));
        var plugins = actual.getJSONArray("plugins").toList(JSONObject.class);
        assertEquals(expected.getJSONArray("plugins").size(), plugins.size());
        for (var sample : expected.getJSONArray("plugins").toList(JSONObject.class)) {
            var found = plugins.stream().filter(p -> p.get("kind").equals(sample.get("kind"))
                && p.get("version").equals(sample.get("version"))).findFirst().orElseThrow();
            for (var field : List.of("available", "reason", "terminal", "input", "output", "category", "runtime",
                    "name", "pluginId")) assertEquals(sample.get(field), found.get(field), field + " " + found.get("kind"));
            if (found.getBooleanValue("available")) assertEquals(sample.get("instanceId"), found.get("instanceId"));
            for (var parameter : sample.getJSONArray("parameters").toList(JSONObject.class)) {
                var param = found.getJSONArray("parameters").getJSONObject(0);
                assertEquals(parameter.get("key"), param.get("key"));
                for (var key : List.of("min", "max", "defaultValue", "step")) {
                    assertEquals(parameter.getDouble(key), param.getDouble(key));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"kind", "builtinVersion", "unrelated", "length80", "length81", "length96"})
    void registryOnlyExtensionsCannotDisableInstalledChains(String scenario) throws Exception {
        var before = send(Route.Catalog, "Catalog", null, null);
        var store = catalog.getJSONArray("plugins").toList(JSONObject.class).stream()
            .filter(p -> "image.asset.store".equals(p.get("kind"))).findFirst().orElseThrow();
        var registered = new ArrayList<>(environment.registered());
        String version = registered.stream().filter(v -> !v.version().equals(store.get("version")))
            .findFirst().orElseThrow().version();
        String id = switch (scenario) {
            case "kind" -> store.getString("kind");
            case "builtinVersion" -> store.getString("pluginId");
            case "length80" -> "org." + "a".repeat(76);
            case "length81" -> "org." + "a".repeat(77);
            case "length96" -> "org." + "a".repeat(92);
            default -> "org.unrelated";
        };
        registered.add(new PluginFlowEnvironment.Version(id, version));
        when(environment.registered()).thenReturn(registered);

        var actual = send(Route.Catalog, "Catalog", null, null);
        var schema = SharedApifox.responseSchema("page:VisionPlugins:flowCatalog").requiredAt("/properties/data");
        JSONSchema.of(JSON.parseObject(schema.toString())).assertValidate(actual);
        assertEquals(actual, send(Route.Catalog, "Catalog", null, null));
        for (String field : List.of("creationEnabled", "reason", "channels")) {
            assertEquals(catalog.get(field), actual.get(field), field);
        }
        var plugins = actual.getJSONArray("plugins").toList(JSONObject.class);
        var extra = plugins.stream().filter(p -> id.equals(p.get("pluginId")) && version.equals(p.get("version")))
            .findFirst().orElseThrow();
        assertEquals(before.getJSONArray("plugins").toList(JSONObject.class),
            plugins.stream().filter(p -> p != extra).toList());
        assertFalse(extra.getBooleanValue("available"));
        assertFalse(extra.getString("reason").isBlank());
        assertEquals("PYTHON", extra.get("runtime"));
        assertEquals("uninstalled", extra.get("instanceId"));
        assertEquals("ANALYSIS", extra.get("category"));
        assertNotEquals(store.get("kind"), extra.get("kind"));
        if (id.length() <= 80) assertEquals(id, extra.get("name"));
        for (String design : List.of("Capture", "Metric", "Contrast", "Python")) {
            assertEquals(Route.Validate.data("Valid" + design), send(Route.Validate, "Valid" + design, null, draft(design)));
            var created = send(Route.Create, "Create" + design, null, submission(design));
            var read = send(Route.Detail, "DetailQueued", created.getString("taskId"), null);
            assertEquals(draft(design).get("graph"), read.get("graph"));
            assertEquals(created.get("executionId"), read.get("selectedExecutionId"));
        }
        assertEquals(4, saved.size());
        var invalid = submission("Capture");
        invalid.getJSONObject("task").getJSONObject("graph").getJSONArray("nodes").getJSONObject(1).put("version", version);
        send(Route.Create, "Create409", null, invalid);
        assertEquals(4, saved.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"image.asset.store", "zlm.getSnap"})
    void registryCannotReplaceAMissingRequiredExecutor(String kind) throws Exception {
        var executor = nodes.stream().filter(n -> kind.equals(n.kind())).findFirst().orElseThrow();
        when(executor.kind()).thenReturn(null);
        var registered = new ArrayList<>(environment.registered());
        var required = catalog.getJSONArray("plugins").toList(JSONObject.class).stream()
            .filter(p -> kind.equals(p.get("kind"))).findFirst().orElseThrow();
        registered.add(new PluginFlowEnvironment.Version(required.getString("pluginId"), required.getString("version")));
        when(environment.registered()).thenReturn(registered);
        var actual = send(Route.Catalog, "Catalog", null, null);
        assertFalse(actual.getBooleanValue("creationEnabled"));
        assertTrue(actual.getJSONArray("channels").isEmpty());
        send(Route.Create, "Create409", null, submission("Capture"));
        verify(records, never()).publish(any(), any());
        verify(tasks, never()).create(any(), any());
    }

    private String reason() throws Exception {
        return send(Route.Catalog, "Catalog", null, null).getJSONArray("plugins").toList(JSONObject.class)
            .stream().filter(p -> worker.equals(p.get("instanceId"))).findFirst().orElseThrow().getString("reason");
    }

    @Test
    void managementSwitchIsSeparateFromInstallationAndExistingBuiltins() throws Exception {
        when(environment.management()).thenReturn(PluginFlowEnvironment.Management.DISABLED);
        String hint = "请在「业务设置」中开启「Python 插件管理」";
        assertEquals(hint, reason());
        var disabled = send(Route.Instance, "InstanceUnavailable", worker, null);
        assertEquals(hint, disabled.getString("reason"));
        assertTrue(disabled.getJSONArray("actions").isEmpty());
        send(Route.InstanceControl, "InstanceControl403", worker, command("STOP", disabled.getString("revision")));
        send(Route.Create, "Create409", null, submission("Python"));
        verify(process, never()).stop(any());
        verify(tasks, never()).create(any(), any());
        verify(records, never()).publish(any(), any());
        send(Route.Create, "CreateMetric", null, submission("Metric"));
        installed.set(false);
        assertFalse(reason().contains("业务设置"));
        var unavailable = send(Route.Instance, "InstanceUnavailable", worker, null);
        assertEquals(Route.Instance.data("InstanceUnavailable").get("state"), unavailable.get("state"));
        assertFalse(unavailable.getString("reason").contains("业务设置"));
        installed.set(true);
        when(environment.python()).thenReturn(false);
        assertFalse(reason().contains("业务设置"));
        send(Route.InstanceControl, "InstanceControl503", worker, command("STOP", disabled.getString("revision")));
        when(environment.python()).thenReturn(true);
        when(environment.management()).thenReturn(PluginFlowEnvironment.Management.UNAVAILABLE);
        assertFalse(reason().contains("业务设置"));
        send(Route.InstanceControl, "InstanceControl503", worker, command("STOP", disabled.getString("revision")));
        verify(process, never()).stop(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Edge", "Binding", "Channel", "Graph", "Param"})
    void invalidDiagramNeverWritesEvenWhenValidationIsBypassed(String reason) throws Exception {
        String scenario = "Invalid" + reason;
        var body = submission(reason.equals("Binding") ? "Python" : "Metric");
        var task = body.getJSONObject("task");
        var graph = task.getJSONObject("graph");
        var nodes = graph.getJSONArray("nodes");
        var edges = graph.getJSONArray("edges");
        switch (reason) {
            case "Edge" -> edges.getJSONObject(edges.size() - 1).put("fromPort", "image");
            case "Binding" -> nodes.getJSONObject(2).put("version", "2.0.0");
            case "Channel" -> when(records.online(anyString(), anyString())).thenReturn(false);
            case "Graph" -> edges.clear();
            case "Param" -> nodes.getJSONObject(3).getJSONObject("config").put("threshold", 256);
        }
        assertEquals(Route.Validate.data(scenario), send(Route.Validate, scenario, null, task));
        send(Route.Create, List.of("Binding", "Channel").contains(reason) ? "Create409" : "Create400", null, body);
        verify(records, never()).publish(any(), any());
        verify(tasks, never()).create(any(), any());
        assertTrue(saved.isEmpty());
    }

    private Task running(String name) throws Exception {
        var accepted = send(Route.Create, "Create" + name, null, submission(name));
        var id = accepted.getString("taskId");
        change(saved.get(id), id, "RUNNING", 1);
        runs.put(id, List.of(new Execution(accepted.getString("executionId"), 1, "RUNNING", null, null, null)));
        return saved.get(id);
    }

    @Test
    void staleTaskCommandAndLostAccessLeaveTheReadbackUnchanged() throws Exception {
        String id = running("Metric").taskId();
        for (var stage : List.of("Paused", "Resumed", "Stopped")) {
            var expected = detail(stage).getJSONObject("task");
            var before = saved.get(id);
            String action = switch (stage) {
                case "Paused" -> "PAUSE";
                case "Resumed" -> "RESUME";
                default -> "STOP";
            };
            var input = JSONObject.of("action", action, "expectedVersion", before.version() - 1);
            send(Route.TaskControl, "TaskControl409", id, input);
            assertSame(before, saved.get(id));
            input.put("expectedVersion", before.version());
            when(records.enabled(1)).thenReturn(false);
            send(Route.TaskControl, "TaskControl403", id, input);
            assertSame(before, saved.get(id));
            when(records.enabled(1)).thenReturn(true);
            assertEquals(id, send(Route.TaskControl, "Task" + stage, id, input).get("taskId"));
            if (action.equals("STOP")) {
                var cancelling = saved.get(id);
                assertEquals("CANCELLING", send(Route.Detail, "Detail" + stage, id, null)
                    .getJSONObject("task").get("state"));
                change(cancelling, id, "CANCELLED", cancelling.version() + 1);
            }
            var after = send(Route.Detail, "Detail" + stage, id, null).getJSONObject("task");
            assertEquals(expected.get("state"), after.get("state"));
            assertEquals(expected.get("actions"), after.get("actions"));
            assertEquals(after, send(Route.List, "List" + stage, null, null).getJSONArray("items").getJSONObject(0));
            assertEquals(before.version() + (action.equals("STOP") ? 2 : 1), after.getIntValue("version"));
        }
    }

    private Task legacy(Task python) {
        var plan = new OrchestrationCompiler().compile(VisionTemplateGraph.BUILTIN);
        var t = detail("Legacy").getJSONObject("task");
        var id = t.getString("taskId");
        var binding = new Binding("2", VisionTemplateGraph.OFFICIAL, t.getString("releaseId"), plan.graphSha256(),
            plan.planSha256(), t.getString("deviceId"), t.getString("channelId"), "DEVICE_CHANNEL",
            t.getIntValue("intervalSeconds"), 300);
        var old = new Task(id, t.getString("taskName"), false, t.getString("state"), t.getIntValue("version"),
            binding, plan.normalizedGraphJson(), plan.planJson(), t.getString("deviceName"), t.getString("channelName"),
            t.getString("health"), 2, null, python.payload(), 1);
        saved.put(id, old);
        return old;
    }

    @Test
    void siteAdminCanReadOriginalPersonTaskButCannotControlItHere() throws Exception {
        var python = running("Python");
        var old = legacy(python);
        var legacy = send(Route.Detail, "DetailLegacy", old.taskId(), null);
        var task = legacy.getJSONObject("task");
        for (var key : List.of("taskId", "source", "actions", "plugins")) {
            assertEquals(detail("Legacy").getJSONObject("task").get(key), task.get(key), key);
        }
        assertEquals(task, send(Route.List, "ListLegacy", null, JSONObject.of("keyword", old.taskId()))
            .getJSONArray("items").getJSONObject(0));
        send(Route.TaskControl, "TaskControl403", old.taskId(),
            JSONObject.of("action", "STOP", "expectedVersion", old.version()));
        verify(tasks, never()).cancel(any());
        assertSame(old, saved.get(old.taskId()));
        running("Metric");
        var refs = send(Route.List, "ListRefs", null, JSONObject.of("pluginId", pin.pluginId(), "version", pin.version()));
        assertEquals(Route.List.data("ListRefs").get("total"), refs.get("total"));
        assertEquals(3, send(Route.List, "List", null, JSONObject.of("pageSize", 1, "pageNum", 2)).getIntValue("total"));
        var impact = send(Route.Instance, "InstanceRunning", worker, null);
        assertEquals(instance.get("affectedTotal"), impact.get("affectedTotal"));
        assertTrue(impact.getJSONArray("affected").toList(JSONObject.class).stream().anyMatch(t -> old.taskId().equals(t.get("taskId"))));
        saved.remove(old.taskId());
        var changed = send(Route.Instance, "InstanceChanged", worker, null);
        assertEquals(Route.Instance.data("InstanceChanged").get("affectedTotal"), changed.get("affectedTotal"));
        assertNotEquals(impact.get("revision"), changed.get("revision"));
        send(Route.InstanceControl, "InstanceControl409", worker, command("STOP", impact.getString("revision")));
        verify(process, never()).stop(any());
    }

    @Test
    void revisionIncludesInvisibleBindingsAndUnresolvedImpactDisablesAllCommands() throws Exception {
        var t = running("Python");
        for (int i = 0; i < 101; i++) change(t, "btask_vp_" + (100 + i), "RUNNING", 1);
        var before = send(Route.Instance, "InstanceRunning", worker, null);
        assertEquals(102, before.getIntValue("affectedTotal"));
        assertEquals(100, before.getJSONArray("affected").size());
        var last = saved.values().stream().reduce((a, b) -> b).orElseThrow();
        change(last, last.taskId(), "PAUSED", 2);
        var after = send(Route.Instance, "InstanceRunning", worker, null);
        assertEquals(before.get("affected"), after.get("affected"));
        assertNotEquals(before.get("revision"), after.get("revision"));
        send(Route.InstanceControl, "InstanceControl409", worker, command("STOP", before.getString("revision")));
        when(records.activeCount()).thenReturn(103L);
        assertTrue(send(Route.Instance, "InstanceUnavailable", worker, null).getJSONArray("actions").isEmpty());
        send(Route.InstanceControl, "InstanceControl409", worker, command("STOP", after.getString("revision")));
        verify(process, never()).stop(any());
    }

    private JSONObject readInstance(String state) throws Exception {
        String name = "Instance" + state;
        var actual = send(Route.Instance, name, worker, null);
        var sample = Route.Instance.data(name);
        for (var key : List.of("state", "actions", "reason")) assertEquals(sample.get(key), actual.get(key), name + key);
        return actual;
    }

    private JSONObject operate(JSONObject before, String stage, String retryOf) throws Exception {
        String scenario = "Operation" + stage;
        var expected = Route.InstanceControl.data(scenario).getJSONObject("operation");
        var payload = command(expected.getString("action"), before.getString("revision"));
        if (retryOf != null) payload.put("retryOf", retryOf);
        var result = send(Route.InstanceControl, scenario, worker, payload);
        var op = result.getJSONObject("operation");
        assertEquals(worker, result.get("instanceId"));
        assertEquals(expected.keySet(), op.keySet());
        for (var key : List.of("action", "state", "retryable", "errorCode")) assertEquals(expected.get(key), op.get(key));
        assertEquals(retryOf, op.get("retryOf"));
        assertEquals(result, send(Route.InstanceControl, scenario, worker, payload));
        payload.put("expectedRevision", UUID.randomUUID().toString());
        send(Route.InstanceControl, "InstanceControl409", worker, payload);
        return op;
    }

    @Test
    void instanceLifecycleAndFailedStartupRetryAreReadBackWithoutTaskHints() throws Exception {
        ready.set(false);
        legacy(running("Python"));
        readInstance("Idle");
        ready.set(true);
        var current = readInstance("Running");
        var states = Map.of("Stop", "Stopped", "Start", "Started", "Restart", "Restarted", "Failed", "Failed", "Retry", "Retried");
        String retry = null;
        for (var stage : List.of("Stop", "Start", "Restart", "Failed", "Retry")) {
            startFails.set(stage.equals("Failed"));
            var op = operate(current, stage, retry);
            var next = readInstance(states.get(stage));
            assertNotEquals(current.get("revision"), next.get("revision"));
            assertEquals(op, next.getJSONArray("operations").getJSONObject(0));
            if (stage.equals("Stop")) send(Route.Create, "Create409", null, submission("Python"));
            if (stage.equals("Failed")) retry = op.getString("operationId");
            current = next;
        }
        assertEquals(5, current.getJSONArray("operations").size());
        assertFalse(current.getJSONArray("operations").getJSONObject(1).getBooleanValue("retryable"));
        verify(process, times(3)).stop(pin);
        verify(process, times(4)).start(pin);
        verifyNoInteractions(transport);
    }

    private VisionNodeExecutionContext context(Task task, String executionId, int attempt) {
        var b = task.binding();
        return new VisionNodeExecutionContext(task.taskId(), executionId, attempt, "frame_" + attempt, clock.instant(),
            new VisionNodeExecutionContext.Source(b.device(), b.channel()),
            new VisionNodeExecutionContext.Orchestration(b.release(), b.graphSha()), attempt, Set.of(), b.frameTtlSeconds());
    }

    private static VisionNodeExecutor input(String kind, Map<String, Object> values) {
        return new VisionNodeExecutor() {
            @Override public String kind() { return kind; }
            @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
                return VisionNodeResult.success(values);
            }
        };
    }

    private void grant(VisionNodeExecutionContext context) {
        var asset = new ImageAssetDTO();
        asset.setAssetId("frame_asset");
        asset.setOwnerId(context.taskId());
        asset.setOwnerType("VISION_PIPELINE");
        asset.setStatus("AVAILABLE");
        asset.setChecksum("a".repeat(64));
        asset.setExpiresAt(LocalDateTime.ofInstant(clock.instant().plusSeconds(300), ZoneId.systemDefault()));
        var source = new ImageAssetSourceDTO();
        source.setAssetId(asset.getAssetId());
        source.setSourceType("VISION_FRAME");
        source.setSourceTaskId(context.taskId());
        source.setSourceEntityId(context.frameId());
        source.setSourceMetadata(JSONObject.of("executionId", context.executionId(), "deviceId", context.source().deviceId(),
            "channelId", context.source().channelId(), "fencingToken", context.fencingToken()));
        when(assets.getByAssetId(asset.getAssetId())).thenReturn(asset);
        when(assets.getSourceByAssetId(asset.getAssetId())).thenReturn(source);
    }

    private VisionPipelineFrameRuntime runtime(VisionNodeExecutionContext context, String type) throws Exception {
        // Two synthetic pixels with mean brightness 52.5 or luminance difference 43.5.
        var pixels = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB);
        boolean contrast = type.equals("Contrast");
        pixels.setRGB(0, 0, contrast ? 0 : 0x343434);
        pixels.setRGB(1, 0, contrast ? 0x032d8e : 0x353535);
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(pixels, "png", bytes));
        AssetReadClient reader = (id, access) -> new AssetReadClient.AssetBytes(bytes.toByteArray(), "image/png", "a".repeat(64));
        var props = new ImageProperties();
        var providers = new DefaultListableBeanFactory();
        providers.registerSingleton("catalog", local);
        var detector = new VisionPythonPersonNodeExecutor(executor, providers.getBeanProvider(TrustedPythonPluginCatalog.class),
            new VisionPythonRuntimeProperties());
        var expires = type.equals("Python") ? clock.instant().plusSeconds(45) : Instant.MAX;
        var access = new ImageAccessGrant("frame_asset", "grant_" + UUID.randomUUID(), expires, context.fencingToken());
        var nodes = new ArrayList<>(List.of(input("zlm.getSnap", Map.of()),
            input("image.asset.store", Map.of("grant", access, "imageAssetRef", access.imageAssetRef())),
            new VisionBrightnessNodeExecutor(reader, props), new VisionContrastNodeExecutor(reader, props),
            new VisionMetricThresholdNodeExecutor(), new VisionMetricReporterNodeExecutor()));
        if (type.equals("Python")) {
            nodes.add(detector);
            nodes.add(new VisionPersonConfidenceNodeExecutor());
            nodes.add(new VisionEventReporterNodeExecutor());
        }
        return new VisionPipelineFrameRuntime(nodes, operations);
    }

    private PythonWorkerResponse detected() {
        return PythonWorkerResponse.success(Map.of("hasPerson", true, "confidence", 0.93,
            "imageAssetRef", "frame_asset", "observedAt", clock.instant().toString()));
    }

    private void execute(Task task, VisionNodeExecutionContext context, String type, boolean fail) throws Exception {
        var plan = new PluginFlowCompiler().compile(task.graph());
        try (var runtime = runtime(context, type)) {
            String error = null;
            if (fail) error = assertThrows(VisionRuntimeException.class, () -> runtime.execute(plan, context)).code().name();
            else runtime.execute(plan, context);
            operations.finishFrame(context.taskId(), context.executionId(), context.attempt(), context.frameId(), error);
        }
    }

    private JSONObject verifyHistory(Task task, String name, String executionId) throws Exception {
        var expected = detail(name);
        var actual = send(Route.Detail, "Detail" + name, task.taskId(), JSONObject.of("executionId", executionId));
        assertEquals(executionId, actual.get("selectedExecutionId"));
        assertEquals(expected.get("recordLimit"), actual.get("recordLimit"));
        var sample = expected.getJSONArray("records");
        var calls = actual.getJSONArray("records");
        assertEquals(sample.size(), calls.size(), name);
        for (int i = 0; i < sample.size(); ++i) {
            var row = calls.getJSONObject(i);
            assertEquals(executionId, row.getString("executionId"));
            var target = sample.getJSONObject(i);
            for (var key : List.of("nodeId", "pluginId", "instanceId", "version", "attempt", "source", "state",
                    "retryable", "metric", "belowThreshold", "errorCode")) assertEquals(target.get(key), row.get(key), name + i + key);
            for (var key : List.of("value", "threshold")) assertEquals(target.getDouble(key), row.getDouble(key), key);
        }
        return actual;
    }

    @ParameterizedTest
    @ValueSource(strings = {"Capture", "Metric", "Contrast", "Python"})
    void committedFrameCanBeInspectedByExactExecution(String type) throws Exception {
        if (!type.equals("Python")) {
            when(environment.python()).thenReturn(false);
            installed.set(false);
        }
        var task = running(type);
        var id = runs.get(task.taskId()).get(0).id();
        when(transport.execute(any(), any(), any())).thenReturn(detected());
        execute(task, context(task, id, 1), type, false);
        verifyHistory(task, type, id);
        if (!type.equals("Python")) verifyNoInteractions(transport);
    }

    @Test
    void sameExecutionIncludesPriorAttemptAndDoesNotAbsorbAnotherExecution() throws Exception {
        var t = running("Python");
        var current = runs.get(t.taskId()).get(0).id();
        var previous = detail("Previous").getString("selectedExecutionId");
        runs.put(t.taskId(), List.of(new Execution(current, 2, "RUNNING", null, null, null),
            new Execution(previous, 1, "FAILED", null, null, null)));
        var node = new PluginFlowCompiler().compile(t.graph()).nodes().get(2);
        for (String id : List.of(previous, current)) {
            var ctx = context(t, id, 1);
            operations.observations().observe(ctx, node, VisionNodeInput.empty(), null,
                () -> VisionNodeResult.failure(VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE, "private"));
            operations.finishFrame(t.taskId(), id, 1, ctx.frameId(), "WORKER_TIMEOUT");
        }
        when(transport.execute(any(), any(), any())).thenReturn(detected());
        execute(t, context(t, current, 2), "Python", false);
        verifyHistory(t, "History", current);
        verifyHistory(t, "Previous", previous);
    }

    @Test
    void manualRecomputeRequiresTheOriginalLeaseAndKeepsEarlierFailures() throws Exception {
        var task = running("Python");
        legacy(task);
        var id = runs.get(task.taskId()).get(0).id();
        var context = context(task, id, 1);
        grant(context);
        when(transport.execute(any(), any(), any())).thenReturn(PythonWorkerResponse.failure("WORKER_UNAVAILABLE", "private"),
            PythonWorkerResponse.failure("TIMEOUT", "private"), detected());
        execute(task, context, "Python", true);
        when(records.live(task.taskId(), id, 1)).thenReturn(true);
        var failure = verifyHistory(task, "Failure", id);
        var retry = failure.getJSONArray("records").getJSONObject(3).getString("invocationId");
        // The transport timeout closed the old process. A later local start restores readiness.
        ready.set(true);
        var before = readInstance("Retryable");
        var command = command("RETRY", before.getString("revision"));
        command.put("retryOf", retry);
        when(records.live(task.taskId(), id, 1)).thenReturn(false);
        var lost = send(Route.Detail, "DetailFailure", task.taskId(), null);
        assertFalse(lost.getJSONArray("records").getJSONObject(3).getBooleanValue("retryable"));
        assertFalse(send(Route.Instance, "InstanceRunning", worker, null).getJSONArray("actions").contains("RETRY"));
        send(Route.InstanceControl, "InstanceControl409", worker, command);
        verify(transport, times(2)).execute(any(), any(), any());
        when(records.live(task.taskId(), id, 1)).thenReturn(true);
        assertEquals(failure, verifyHistory(task, "Failure", id));
        var result = operate(before, "Recompute", retry);
        assertEquals(result, readInstance("Recomputed").getJSONArray("operations").getJSONObject(0));
        var after = verifyHistory(task, "Retried", id);
        assertEquals(retry, after.getJSONArray("records").getJSONObject(6).get("retryOf"));
        send(Route.InstanceControl, "InstanceControl409", worker, command);
        verify(transport, times(3)).execute(any(), any(), any());
    }

    @Test
    void revokedWhileAcquiringProcessLockDoesNotExposeResultOrStopWorker() throws Exception {
        var before = readInstance("Running");
        when(records.enabled(1)).thenReturn(true, false);
        send(Route.InstanceControl, "InstanceControl403", worker, command("STOP", before.getString("revision")));
        verify(process, never()).stop(any());
        when(records.enabled(1)).thenReturn(true);
        assertEquals(before, readInstance("Running"));
    }

    @Test
    void failedBindingRollsBackTheReleaseAndFirstExecution() throws Exception {
        doThrow(new DataAccessResourceFailureException("internal bind failure")).when(execution).bind(any(), any(), any(), any());
        doAnswer(call -> {
            assertEquals(1, requests.size());
            assertEquals(1, releases.size());
            requests.clear();
            releases.clear();
            return null;
        }).when(tx).rollback(any());
        send(Route.Create, "Create503", null, submission("Capture"));
        verify(tx).rollback(any());
        verify(tx, never()).commit(any());
        assertTrue(requests.isEmpty());
        assertTrue(releases.isEmpty());
        assertEquals(Route.List.data("ListEmpty"), send(Route.List, "ListEmpty", null, null));
    }

    @Test
    void concurrentWinnerIsReadAfterRollbackAndOnlyReplayedForTheSameContent() throws Exception {
        var request = submission("Capture");
        var accepted = send(Route.Create, "CreateCapture", null, request);
        var winner = requests.values().iterator().next();
        doReturn(null, null, winner).when(tasks).findCreateResultByIdempotency(any(), any(), any(), any());
        doThrow(new org.springframework.dao.DuplicateKeyException("concurrent winner")).when(records).publish(any(), any());
        assertEquals(accepted, send(Route.Create, "CreateCapture", null, request));
        verify(tx).rollback(any());
        verify(tx).commit(any());
        request.put("task", draft("Python"));
        send(Route.Create, "Create409", null, request);
        assertEquals(1, saved.size());
        verify(tasks).create(any(), any());
    }

    @Test
    void revokedAfterDispatchReturnsOnlyForbiddenAndTheOperationCannotRunTwice() throws Exception {
        var task = running("Python");
        var id = runs.get(task.taskId()).get(0).id();
        var ctx = context(task, id, 1);
        grant(ctx);
        when(records.live(task.taskId(), id, 1)).thenReturn(true);
        when(transport.execute(any(), any(), any())).thenReturn(PythonWorkerResponse.failure("WORKER_UNAVAILABLE", "private"),
            PythonWorkerResponse.failure("TIMEOUT", "private")).thenAnswer(call -> {
                when(records.enabled(1)).thenReturn(false);
                return detected();
            });
        execute(task, ctx, "Python", true);
        ready.set(true);
        var failure = verifyHistory(task, "Failure", id);
        var input = command("RETRY", readInstance("Retryable").getString("revision"));
        input.put("retryOf", failure.getJSONArray("records").getJSONObject(3).getString("invocationId"));
        send(Route.InstanceControl, "InstanceControl403", worker, input);
        send(Route.InstanceControl, "InstanceControl403", worker, input);
        when(records.enabled(1)).thenReturn(true);
        var instance = send(Route.Instance, "InstanceRunning", worker, null);
        assertEquals(1, instance.getJSONArray("operations").size());
        assertEquals("FAILED", instance.getJSONArray("operations").getJSONObject(0).get("state"));
        assertFalse(instance.getJSONArray("actions").contains("RETRY"));
        verify(transport, times(3)).execute(any(), any(), any());
    }
}
