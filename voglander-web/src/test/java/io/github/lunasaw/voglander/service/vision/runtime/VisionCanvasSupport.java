package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import javax.imageio.ImageIO;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerJob;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.*;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateDraftManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.entity.vision.VisionOrchestrationRevisionDO;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPluginContractDO;
import io.github.lunasaw.voglander.repository.mapper.vision.*;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationRevisionMapper.Snapshot;
import io.github.lunasaw.voglander.service.image.CaptureStreamLease;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.vision.python.*;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionZlmSnapshotNodeExecutor;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.api.vision.pipeline.*;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;

/** Frozen HTTP responses, real managers/services and in-memory mapper, media and worker doubles. */
abstract class VisionCanvasSupport {
    static final String ROOT = "/api/v1/vision/pipeline-templates";
    static final String DRAFTS = ROOT + "/drafts";
    static final String CANVAS = DRAFTS + "/{draftId}/canvas";
    static final String RELEASE = ROOT + "/{releaseId}/canvas";
    static final String DETAIL = DRAFTS + "/{draftId}/detail";
    static final String SAVE = DRAFTS + "/{draftId}/save";
    static final String VALIDATE = DRAFTS + "/{draftId}/validate";
    static final String TRIAL = DRAFTS + "/{draftId}/trial";
    static final String PUBLISH = DRAFTS + "/{draftId}/publish";
    static final String TASKS = "/api/v1/vision/pipeline-tasks";
    static final String PREVIEW = TASKS + "/preview";
    static final String GRANTS = ROOT + "/{releaseId}/grants";
    static final String CHANNELS = ROOT + "/{releaseId}/channels";
    private static final String PREFIX = "page:VisionPipeline:";
    private final Map<String, String> bindings = new HashMap<>();
    final CanvasTaskStore tasks = new CanvasTaskStore();
    VisionPipelineBindings pipeline;
    final CanvasDraftStore store = new CanvasDraftStore();
    final VisionTemplateMapper templates = mock(VisionTemplateMapper.class);
    final VisionPluginContractMapper contracts = mock(VisionPluginContractMapper.class);
    final Map<String, Snapshot> revisions = new LinkedHashMap<>();
    final List<PythonWorkerJob> jobs = new ArrayList<>();
    final VisionPythonRuntimeProperties properties = new VisionPythonRuntimeProperties();
    final JSONObject camera = expected("channels", "GET", CHANNELS).getJSONArray("data").getJSONObject(0);
    final String deviceId = camera.getString("deviceId");
    final String channelId = camera.getString("channelId");
    @TempDir Path samples;
    VisionReleaseService releases;
    VisionTemplateService access;
    MockMvc mvc;
    String initial;
    String current;
    String draft;
    double score;
    private byte[] person;
    private final ValidatorFactory validators = Validation.buildDefaultValidatorFactory();

    @AfterEach
    void closeValidator() {
        validators.close();
    }

    @BeforeEach
    void setup() throws Exception {
        var auth = mock(AuthService.class);
        for (long id : List.of(1L, 31L)) {
            var actor = new UserDTO();
            actor.setId(id);
            actor.setStatus(1);
            when(auth.getUserByToken("actor" + id)).thenReturn(actor);
            when(templates.enabled(id)).thenReturn(1);
        }
        var resolver = new AuthenticatedUserResolver(auth);
        var validator = validators.getValidator();
        var orchestration = storage();
        var manager = new VisionTemplateManager(templates, mock(VisionTemplateTaskMapper.class), mock(BizTaskManager.class));
        var users = mock(UserManager.class);
        when(users.hasEnabledUserGrant(eq(31L), anyString())).thenReturn(true);
        var inference = inference(orchestration);
        access = new VisionTemplateService(manager, users, releases);
        var inputs = new VisionTemplateTrial.Inputs(samples.resolve("empty.jpg").toString(), samples.resolve("person.jpg").toString());
        var validation = new ImageValidationService();
        var limits = new ImageProperties();
        var trials = new VisionTemplateTrial(inputs, inference, validation, limits, properties);
        var draftManager = store.transactional(new VisionTemplateDraftManager(store, templates, orchestration));
        var drafts = new VisionTemplateDraftService(access, manager, draftManager, orchestration, releases, trials);
        pipeline = cameras(manager, users);
        var previews = new VisionTemplatePreviewService(access, pipeline, snapshot(), inference, validation, limits);
        mvc = MockMvcBuilders.standaloneSetup(new VisionTemplateController(resolver, validator, access),
            new VisionTemplateDraftController(resolver, validator, drafts),
            new VisionTemplateCanvasController(resolver, validator, drafts),
            new VisionTemplateTaskController(resolver, validator, tasks.service(access, manager, pipeline), previews))
            .addFilters(new RepeatableFilter()).addInterceptors(new JwtAuthInterceptor(auth)).build();
        var installed = exchange(post(ROOT + "/publish"), 1, 200);
        initial = installed.getJSONObject("data").getString("releaseId");
        bind(data("publishAdmin", "POST", ROOT + "/publish").getString("releaseId"), initial);
        assertEquals(expected("publishAdmin", "POST", ROOT + "/publish"), installed);
        draft = create("upgradeDraft");
    }

    private VisionOrchestrationManager storage() {
        var pointers = mock(VisionOrchestrationMapper.class);
        var versions = mock(VisionOrchestrationRevisionMapper.class);
        when(templates.lockTemplate()).thenAnswer(c -> current == null ? null : 1);
        when(templates.published()).thenAnswer(c -> current);
        when(templates.managed(VisionTemplateGraph.OFFICIAL)).thenReturn(true);
        when(templates.version(anyString())).thenAnswer(c -> {
            var row = revisions.get(c.getArgument(0, String.class));
            return row == null ? null : new VisionTemplateMapper.Version(row.templateId(), row.revision(),
                current.equals(row.releaseId()));
        });
        when(templates.catalog(1L)).thenAnswer(c -> revisions.values().stream()
            .sorted(Comparator.comparingInt(Snapshot::revision).reversed())
            .map(r -> new VisionTemplateMapper.Entry(r.templateId(), r.releaseId(), r.revision(),
                current.equals(r.releaseId()), true, true, r.graph())).toList());
        when(pointers.createDraft(anyString(), eq("1"), any())).thenReturn(1);
        when(pointers.publish(anyString(), eq("1"), eq(0), anyString(), any())).thenReturn(1);
        when(pointers.upgrade(anyString(), anyString(), anyInt(), anyString(), anyString(), any())).thenAnswer(c ->
            current.equals(c.getArgument(3)) && revisions.get(current).revision() == c.getArgument(2, Integer.class) ? 1 : 0);
        when(versions.insert(any(VisionOrchestrationRevisionDO.class))).thenAnswer(c -> {
            VisionOrchestrationRevisionDO row = c.getArgument(0);
            current = row.getRevisionId();
            assertNull(revisions.put(current, new Snapshot(row.getCreatedBy(), row.getOrchestrationId(), current,
                row.getRevisionNo(), row.getGraphJson(), row.getGraphSha256(), row.getCompiledPlanJson(), row.getPlanSha256())));
            return 1;
        });
        when(versions.published(anyString())).thenAnswer(c -> revisions.get(c.getArgument(0, String.class)));
        when(contracts.insert(any(VisionPluginContractDO.class))).thenAnswer(c -> {
            VisionPluginContractDO row = c.getArgument(0);
            when(contracts.pin(row.getContractId())).thenReturn(new VisionPluginContractMapper.Pin(row.getSiteKey(),
                row.getPluginId(), row.getPluginVersion(), row.getManifestSha256(), row.getPortsJson(),
                row.getCapabilitiesJson(), row.getContractSha256(), row.getExecutorType(), row.getEntrypoint()));
            return 1;
        });
        return new VisionOrchestrationManager(pointers, versions, contracts, templates);
    }

    private VisionTemplateInference inference(VisionOrchestrationManager orchestration) throws Exception {
        var trial = data("trialCanvasPassed", "POST", TRIAL).getJSONObject("trial");
        var frames = trial.getJSONArray("samples");
        score = frames.getJSONObject(1).getDoubleValue("confidence");
        Path file = samples.resolve("empty.jpg");
        assertTrue(ImageIO.write(new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), "jpeg", file.toFile()));
        byte[] empty = Files.readAllBytes(file);
        person = Base64.getDecoder().decode(data("preview", "POST", PREVIEW).getString("imageBase64"));
        Files.write(samples.resolve("person.jpg"), person);
        bind(frames.getJSONObject(0).getString("sha256"), sha(empty));
        bind(frames.getJSONObject(1).getString("sha256"), sha(person));
        properties.setEnabled(true);
        properties.setBundleSha256("a".repeat(64));
        properties.setManifestSha256("b".repeat(64));
        properties.setModelAssetSha256(trial.getString("modelSha256"));
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        releases = new VisionReleaseService(orchestration, Optional.of(catalog));
        var factory = new StaticListableBeanFactory();
        factory.addBean("catalog", catalog);
        var provider = factory.getBeanProvider(TrustedPythonPluginCatalog.class);
        var supervisor = mock(PythonRuntimeSupervisor.class);
        when(supervisor.isReady(any())).thenReturn(true);
        var worker = mock(PythonWorkerTransport.class);
        var images = new VisionImageAssetReadClient(mock(ImageAssetManager.class), mock(ImageStorageService.class));
        when(worker.execute(any(), any(), any())).thenAnswer(c -> {
            PythonWorkerJob job = c.getArgument(0);
            jobs.add(job);
            var image = images.read(job.imageAssetRef(), job.grant());
            boolean present = Arrays.equals(image.bytes(), person);
            if (!present) assertArrayEquals(empty, image.bytes());
            assertEquals(sha(image.bytes()), image.sha256());
            c.<Runnable>getArgument(2).run();
            return PythonWorkerTransport.PythonWorkerResponse.success(Map.of("hasPerson", present,
                "confidence", present ? score : 0d, "imageAssetRef", job.imageAssetRef(),
                "observedAt", job.context().observedAt().toString()));
        });
        var executor = new VisionPythonPluginExecutor(worker, supervisor, provider, properties);
        return new VisionTemplateInference(Optional.of(new VisionPythonPersonNodeExecutor(executor, provider, properties)), images);
    }

    private VisionPipelineBindings cameras(VisionTemplateManager manager, UserManager users) {
        var devices = mock(DeviceManager.class);
        var channels = mock(DeviceChannelManager.class);
        var cameras = new ArrayList<VisionTemplateMapper.Camera>();
        var source = expected("channelsArrange", "GET", CHANNELS).getJSONArray("data");
        for (int i = 0; i < source.size(); i++) {
            var item = source.getJSONObject(i);
            String deviceId = item.getString("deviceId");
            String channelId = item.getString("channelId");
            var device = new DeviceDTO();
            device.setDeviceId(deviceId);
            device.setStatus(DeviceConstant.Status.ONLINE);
            device.setName(item.getString("deviceName"));
            var channel = new DeviceChannelDTO();
            channel.setDeviceId(deviceId);
            channel.setChannelId(channelId);
            channel.setName(item.getString("channelName"));
            channel.setStatus(item.getBooleanValue("online") ? DeviceConstant.Status.ONLINE : DeviceConstant.Status.OFFLINE);
            when(devices.getByDeviceId(deviceId)).thenReturn(device);
            when(channels.getDtoByDeviceId(deviceId, channelId)).thenReturn(channel);
            var row = new VisionTemplateMapper.Camera(deviceId, channelId, device.getName(), channel.getName(),
                item.getBooleanValue("online"));
            cameras.add(row);
            when(templates.camera(deviceId, channelId)).thenReturn(row);
            when(templates.useGrant(eq(1L), anyString(), eq(deviceId), eq(channelId))).thenReturn("admin");
        }
        when(templates.cameras(eq(1L), anyString())).thenReturn(cameras);
        return new VisionPipelineBindings(users, devices, channels, releases, manager);
    }

    private VisionZlmSnapshotNodeExecutor snapshot() {
        var snapshot = mock(VisionZlmSnapshotNodeExecutor.class);
        when(snapshot.execute(any(), any())).thenAnswer(c -> VisionNodeResult.success(Map.of("snapshot",
            new VisionZlmSnapshotNodeExecutor.CapturedSnapshot(mock(CaptureStreamLease.class),
                new SnapshotContent(new ByteArrayInputStream(person), person.length, Instant.now(), () -> {})))));
        return snapshot;
    }

    private static String sha(byte[] input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
    }

    void bind(String placeholder, String value) {
        assertNotNull(value);
        var prior = bindings.putIfAbsent(placeholder, value);
        if (prior != null) assertEquals(prior, value);
    }

    JSONObject expected(String key, String method, String path) {
        var body = SharedApifox.response(PREFIX + key, method, path).body();
        for (var entry : bindings.entrySet()) {
            body = body.replace(JSON.toJSONString(entry.getKey()), JSON.toJSONString(entry.getValue()));
        }
        return JSON.parseObject(body);
    }

    JSONObject data(String key, String method, String path) {
        return expected(key, method, path).getJSONObject("data");
    }

    JSONObject exchange(MockHttpServletRequestBuilder request, long actor, int status) throws Exception {
        if (actor > 0) request.header("Authorization", "Bearer actor" + actor);
        var response = mvc.perform(request).andReturn().getResponse();
        var payload = JSON.parseObject(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(status, response.getStatus(), () -> String.valueOf(payload));
        assertEquals("no-store", response.getHeader("Cache-Control"));
        return payload;
    }

    JSONObject check(MockHttpServletRequestBuilder request, long actor, String key, String method, String path) throws Exception {
        var fixture = SharedApifox.response(PREFIX + key, method, path);
        var result = exchange(request, actor, fixture.status());
        assertEquals(expected(key, method, path), result, key);
        return result.get("data") instanceof JSONObject object ? object : null;
    }

    String create(String key) throws Exception {
        var request = data(key, "POST", DRAFTS);
        request.keySet().retainAll(Set.of("mode", "sourceReleaseId"));
        request.put("idempotencyKey", key);
        var reply = exchange(write(DRAFTS, request), 1, 200);
        var row = reply.getJSONObject("data");
        var sample = data(key, "POST", DRAFTS);
        String id = row.getString("draftId");
        assertTrue(id.matches("vdraft_[0-9a-f]{32}"));
        bind(sample.getString("draftId"), id);
        if ("COPY".equals(row.get("mode"))) {
            assertTrue(row.getString("templateId").matches("vtpl_[0-9a-f]{32}"));
            bind(sample.getString("templateId"), row.getString("templateId"));
        }
        assertEquals(expected(key, "POST", DRAFTS), reply);
        return id;
    }

    MockHttpServletRequestBuilder write(String path, JSONObject input) {
        return post(path, draft).contentType("application/json").content(input.toJSONString());
    }

    JSONObject input(String key) {
        var request = data(key, "POST", CANVAS);
        request.put("expectedVersion", request.getIntValue("version") - 1);
        request.keySet().retainAll(Set.of("expectedVersion", "templateName", "nodes", "edges"));
        return request;
    }

    void save(String key) throws Exception {
        check(write(CANVAS, input(key)), 1, key, "POST", CANVAS);
    }

    void read(String path, String id, String key) throws Exception {
        check(get(path, id), 1, key, "GET", path);
    }

    JSONObject action(String path, int version, String key) throws Exception {
        return check(write(path, JSONObject.of("expectedVersion", version)), 1, key, "POST", path);
    }
}
