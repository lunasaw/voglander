package io.github.lunasaw.voglander.service.vision.runtime;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.image.ImageContent;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.domain.image.StagedImage;
import io.github.lunasaw.voglander.client.domain.image.StoredImage;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.image.ImageAssetStatusEnum;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCreateResultDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Release;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Binding;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Session;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.service.image.CaptureStreamLease;
import io.github.lunasaw.voglander.service.image.CaptureStreamLeaseService;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.FlowGraphSamples;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowValidationException;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog;
import io.github.lunasaw.voglander.service.vision.python.VisionImageAssetReadClient;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService.FlowAccepted;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService.FlowRequest;
import io.github.lunasaw.voglander.service.vision.runtime.node.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The real creation, claim, LiteFlow and image path. Only external operations and storage are substituted. */
@Timeout(15)
class VisionPluginFlowTaskTest {
    private static final String KEY = "flow-request-00000001";
    private final PluginFlowPort port = mock(PluginFlowPort.class);
    private final VisionTemplateManager cameras = mock(VisionTemplateManager.class);
    private final VisionPipelineExecutionManager executions = mock(VisionPipelineExecutionManager.class);
    private final VisionPipelineStateManager states = mock(VisionPipelineStateManager.class);
    private final BizTaskManager business = mock(BizTaskManager.class);
    private final PlatformTransactionManager transaction = mock(PlatformTransactionManager.class);
    private final LongTaskContext context = mock(LongTaskContext.class);
    private final VisionOrchestrationManager oldReleases = mock(VisionOrchestrationManager.class);
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final ImageAssetManager assets = mock(ImageAssetManager.class);
    private final MediaSnapshotAdapter media = mock(MediaSnapshotAdapter.class);
    private final CaptureStreamLease lease = mock(CaptureStreamLease.class);
    private final TrustedPythonPluginCatalog catalog = mock(TrustedPythonPluginCatalog.class);
    private VisionPipelineFrameRuntime runtime;
    private VisionPipelineTaskHandler handler;
    private VisionPipelineTaskService pipelines;
    private FlowRequest request;
    private Release release;
    private Binding binding;
    private BizTaskCreateResultDTO accepted;
    private ImageAssetDTO stored;
    private Map<String, Object> summary;

    private void prepare(String scenario) throws Exception {
        var data = FlowGraphSamples.detail(scenario);
        var task = data.getJSONObject("task");
        request = new FlowRequest(task.getString("taskName"), task.getString("deviceId"), task.getString("channelId"),
            task.getIntValue("intervalSeconds"), data.getJSONObject("graph").toJSONString());
        when(cameras.enabled(1)).thenReturn(true);
        when(cameras.camera(request.deviceId(), request.channelId())).thenReturn(new VisionTemplateManager.Camera(
            request.deviceId(), request.channelId(), task.getString("deviceName"), task.getString("channelName"), true));
        when(port.publish(any(), any(), any(), any(), any())).thenAnswer(call -> {
            CompiledExecutionPlan plan = call.getArgument(4);
            if (release == null) release = new Release(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                1, plan.normalizedGraphJson(), plan.graphSha256(), plan.planJson(), plan.planSha256());
            return release;
        });
        when(port.published(eq("1"), anyString())).thenAnswer(call -> release);
        when(business.create(any(), any())).thenAnswer(call -> {
            accepted = new BizTaskCreateResultDTO(true, call.getArgument(0), call.getArgument(1));
            return accepted;
        });
        when(business.findCreateResultByIdempotency(any(), any(), any(), any())).thenAnswer(call ->
            accepted == null ? null : new BizTaskCreateResultDTO(false, accepted.getAcceptedTask(), accepted.getAcceptedFirstExecution()));
        doAnswer(call -> { binding = call.getArgument(1); return null; }).when(executions).bind(any(), any(), any(), any());
        doAnswer(call -> { summary = call.getArgument(3); return null; }).when(port).saveResult(any(), any(), any(), any());
        when(executions.start(any())).thenAnswer(call -> new Session(binding, null, 0));
        when(transaction.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        boolean python = "Python".equals(scenario);
        var releases = new VisionReleaseService(oldReleases, python ? Optional.of(catalog) : Optional.empty());
        var bindings = new VisionPipelineBindings(null, null, null, releases, cameras);
        var nodes = imageNodes();
        if (python) {
            var pin = new PluginPin("lunasaw.yolo-person", "yolo-person-default", "1.0.0", "1".repeat(64),
                "py311-cpu", "model", "2".repeat(64));
            when(catalog.findByInstanceId(pin.pluginInstanceId())).thenReturn(
                Optional.of(new TrustedPythonPluginCatalog.TrustedPlugin(pin, "3".repeat(64))));
            nodes.add(new VisionNodeExecutor() {
                @Override public String kind() { return "yolo.person"; }
                @Override public VisionNodeResult execute(VisionNodeExecutionContext ctx, VisionNodeInput input) {
                    assertEquals(0.65, ((Number) input.config().get("confidenceMin")).doubleValue());
                    return VisionNodeResult.success(Map.of("hasPerson", true, "confidence", 0.8,
                        "imageAssetRef", input.values().get("imageAssetRef"), "observedAt", ctx.observedAt().toString()));
                }
            });
            nodes.add(new VisionPersonConfidenceNodeExecutor());
            nodes.add(new VisionEventReporterNodeExecutor());
        }
        runtime = new VisionPipelineFrameRuntime(nodes);
        handler = new VisionPipelineTaskHandler(new VisionFrameLoop(runtime), states, bindings, executions,
            Optional.of(port), Optional.of(new TransactionTemplate(transaction)));
        var tasks = new BizTaskCreateService(new LongTaskHandlerRegistry(List.of(handler)), business);
        pipelines = new VisionPipelineTaskService(bindings, executions, tasks, cameras, Optional.of(port));
    }

    private List<VisionNodeExecutor> imageNodes() throws Exception {
        var png = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB);
        png.setRGB(1, 0, 0x808080);
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(png, "png", bytes));
        var frame = bytes.toByteArray();
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame));
        var leases = mock(CaptureStreamLeaseService.class);
        when(lease.getSnapshotUrl()).thenReturn("synthetic");
        when(lease.getNodeServerId()).thenReturn("local");
        when(leases.acquire(request.deviceId(), request.channelId())).thenReturn(lease);
        when(media.capture(any())).thenAnswer(call -> new SnapshotContent(new ByteArrayInputStream(frame),
            frame.length, Instant.now(), () -> { }));
        when(storage.stage(any(), any())).thenAnswer(call -> {
            assertArrayEquals(frame, call.<InputStream>getArgument(1).readAllBytes());
            return new StagedImage("stage", frame.length, digest);
        });
        when(storage.openStaged("stage")).thenAnswer(call -> new ByteArrayInputStream(frame));
        when(storage.promote(any())).thenReturn(new StoredImage("key", frame.length));
        when(storage.open("key")).thenAnswer(call -> new ImageContent(new ByteArrayInputStream(frame), frame.length));
        when(assets.createWithSource(any(), any())).thenAnswer(call -> {
            stored = call.getArgument(0);
            stored.setStatus(ImageAssetStatusEnum.AVAILABLE.name());
            return null;
        });
        when(assets.getByAssetId(anyString())).thenAnswer(call -> stored.getAssetId().equals(call.getArgument(0)) ? stored : null);
        var properties = new ImageProperties();
        var reads = new VisionImageAssetReadClient(assets, storage);
        return new ArrayList<>(List.of(new VisionZlmSnapshotNodeExecutor(leases, media, properties),
            new VisionImageAssetStoreNodeExecutor(storage, assets, new ImageValidationService(), properties),
            new VisionBrightnessNodeExecutor(reads, properties), new VisionContrastNodeExecutor(reads, properties),
            new VisionMetricThresholdNodeExecutor(), new VisionMetricReporterNodeExecutor()));
    }

    private FlowAccepted create() {
        var result = pipelines.createFlow(1, KEY, request);
        when(context.taskId()).thenReturn(result.taskId());
        when(context.executionId()).thenReturn(result.executionId());
        when(context.claimToken()).thenReturn("claim");
        when(context.attempt()).thenReturn(1);
        when(context.scheduleVersion()).thenReturn(1L);
        when(context.heartbeat()).thenReturn(true);
        when(context.leaseRefreshInterval()).thenReturn(Duration.ofSeconds(1));
        when(context.cancellationToken()).thenReturn(mock(TaskCancellationToken.class));
        doThrow(new CancellationException()).when(context).reportProgress(eq(1L), eq(0L), any());
        return result;
    }

    private JSONObject payload() { return JSON.parseObject(accepted.getAcceptedTask().getPayload()); }

    @AfterEach void close() {
        if (runtime != null) runtime.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Capture", "Metric", "Contrast"})
    void createsReplaysAndRunsFirstFrameWithoutPython(String scenario) throws Exception {
        prepare(scenario);
        var result = create();
        var replay = pipelines.createFlow(1, KEY, request);
        assertTrue(result.created());
        assertFalse(replay.created());
        assertEquals(result.taskId(), replay.taskId());
        assertEquals(result.executionId(), replay.executionId());
        assertEquals(accepted.getAcceptedFirstExecution().getExecutionId(), replay.executionId());
        assertEquals("PENDING", accepted.getAcceptedFirstExecution().getState());
        assertEquals("VISION_PLUGIN_FLOW", accepted.getAcceptedTask().getBizKey());
        assertEquals(binding.release(), replay.releaseId());
        assertEquals(request.taskName(), accepted.getAcceptedTask().getTaskName());
        assertTrue(payload().getJSONObject("plugin").isEmpty());
        verify(executions).bind(eq(result.taskId()), eq(binding), any(), any());
        verify(business).create(any(), any());
        verifyNoInteractions(media);
        assertThrows(CancellationException.class, () -> handler.execute(context, payload()));
        assertEquals(result.taskId(), stored.getOwnerId());
        verify(lease).close();
        verifyNoInteractions(catalog, oldReleases, states);
        verify(port).verifyBinding(result.taskId(), binding);
        var ordered = inOrder(port, executions, transaction);
        ordered.verify(executions).ready(any(), any(), eq("store"), eq(stored.getAssetId()), eq(release.planSha256()));
        ordered.verify(port).saveResult(any(), any(), eq(scenario.equals("Capture") ? "store" : "report"), any());
        ordered.verify(executions).finish(any(), any(), isNull(), eq(false));
        ordered.verify(transaction).commit(any());
        ordered.verify(port).finishFrame(eq(result.taskId()), eq(result.executionId()), eq(1), any(), isNull());
        assertNotNull(summary.get("observedAt"));
        if ("Capture".equals(scenario)) {
            assertEquals(Set.of("stored", "observedAt"), summary.keySet());
            assertEquals(true, summary.get("stored"));
            verify(storage, never()).open(any());
        } else {
            assertEquals("Metric".equals(scenario) ? "brightness" : "contrast", summary.get("metric"));
            assertEquals(64d, ((Number) summary.get("value")).doubleValue());
            if ("Metric".equals(scenario)) {
                assertEquals(75, ((Number) summary.get("threshold")).intValue());
                assertEquals(true, summary.get("belowThreshold"));
            } else assertFalse(summary.containsKey("threshold"));
        }
        assertFalse(summary.containsKey("grant"));
        assertFalse(summary.containsKey("imageAssetRef"));
    }

    @Test
    void recoveredCaptureFinishesOriginalCheckpointWithNewClaimAndNoSecondSnapshot() throws Exception {
        prepare("Capture");
        var accepted = create();
        when(context.attempt()).thenReturn(2);
        var time = java.time.LocalDateTime.of(2027, 1, 1, 0, 0);
        var recovery = new VisionPipelineExecutionManager.Recovery("frame_previous", "asset_previous", time);
        when(executions.start(any())).thenReturn(new Session(binding, recovery, 0));
        assertThrows(CancellationException.class, () -> handler.execute(context, payload()));
        verifyNoInteractions(media, storage, assets);
        verify(port).saveResult(argThat(claim -> claim.attempt() == 2), eq("frame_previous"), eq("store"), any());
        verify(port).finishFrame(accepted.taskId(), accepted.executionId(), 2, "frame_previous", null);
        assertEquals(true, summary.get("stored"));
        assertEquals(time.atZone(java.time.ZoneId.systemDefault()).toInstant().toString(), summary.get("observedAt"));
    }

    @Test
    void invalidGraphOrRevocationNeverPublishes() throws Exception {
        prepare("Capture");
        var graph = JSON.parseObject(request.graphJson());
        graph.getJSONArray("edges").clear();
        assertThrows(PluginFlowValidationException.class, () -> pipelines.createFlow(1, KEY,
            new FlowRequest(request.taskName(), request.deviceId(), request.channelId(), 5, graph.toJSONString())));
        assertThrows(VisionRuntimeException.class, () -> pipelines.createFlow(2, KEY, request));
        when(cameras.enabled(1L)).thenReturn(false);
        assertThrows(VisionRuntimeException.class, () -> pipelines.createFlow(1, KEY, request));
        verify(port, never()).publish(any(), any(), any(), any(), any());
        verifyNoInteractions(business, executions, media);
    }

    @Test
    void repeatedKeyWithChangedIntervalCannotCreateOrBindAgain() throws Exception {
        prepare("Metric");
        create();
        var changed = new FlowRequest(request.taskName(), request.deviceId(), request.channelId(),
            request.intervalSeconds() + 1, request.graphJson());
        assertThrows(ServiceException.class, () -> pipelines.createFlow(1, KEY, changed));
        verify(business).create(any(), any());
        verify(executions).bind(any(), any(), any(), any());
    }

    @Test
    void refusesTamperedPlanAndInvalidBindingBeforeCapture() throws Exception {
        prepare("Contrast");
        create();
        var original = release;
        release = new Release(original.owner(), original.orchestrationId(), original.releaseId(), original.revision(),
            original.graph(), original.graphSha256(), original.plan() + " ", original.planSha256());
        var failed = assertThrows(VisionRuntimeException.class, () -> handler.execute(context, payload()));
        assertEquals(VisionStableErrorCode.ORCHESTRATION_PLAN_HASH_MISMATCH, failed.code());
        release = original;
        doThrow(new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED)).when(port).verifyBinding(any(), any());
        assertThrows(VisionRuntimeException.class, () -> handler.execute(context, payload()));
        verifyNoInteractions(media);
        verify(port, never()).saveResult(any(), any(), any(), any());
    }

    @Test
    void staleFrameCannotCommitResultOrCompleteObservation() throws Exception {
        prepare("Metric");
        create();
        doThrow(new VisionPipelineExecutionManager.LostClaim()).when(port).saveResult(any(), any(), any(), any());
        assertEquals(VisionStableErrorCode.VISION_FENCING_TOKEN_STALE,
            assertThrows(VisionRuntimeException.class, () -> handler.execute(context, payload())).code());
        verify(transaction).rollback(any());
        verify(executions, never()).finish(any(), any(), any(), anyBoolean());
        verify(port, never()).finishFrame(any(), any(), anyInt(), any(), any());
    }

    @Test
    void failedReadMarksFrameDegradedWithoutFakeMetric() throws Exception {
        prepare("Metric");
        var result = create();
        when(storage.open("key")).thenThrow(new IOException("temporary"));
        assertThrows(CancellationException.class, () -> handler.execute(context, payload()));
        verify(port, never()).saveResult(any(), any(), any(), any());
        verify(port).finishFrame(eq(result.taskId()), eq(result.executionId()), eq(1), any(), eq("VISION_ASSET_READ_FAILED"));
        verifyNoInteractions(states);
    }

    @Test
    void trustedPersonFlowPersistsPresenceOnceAndRejectsPinDrift() throws Exception {
        prepare("Python");
        var result = create();
        var state = VisionPipelineState.unknown(result.taskId(), "event", "personPresence");
        when(states.current(result.taskId(), "event", "personPresence")).thenReturn(state);
        when(states.apply(any(), any())).thenReturn(new VisionStateMutationResult(
            VisionStateMutationResult.Status.BASELINED, state, null, null));
        assertThrows(CancellationException.class, () -> handler.execute(context, payload()));
        verify(states).apply(argThat(command -> !command.observed()), any());
        assertEquals(false, summary.get("hasPerson"));
        assertFalse(summary.containsKey("imageAssetRef"));
        var trusted = catalog.findByInstanceId("yolo-person-default").orElseThrow();
        when(catalog.findByInstanceId("yolo-person-default")).thenReturn(
            Optional.of(new TrustedPythonPluginCatalog.TrustedPlugin(trusted.pin(), "4".repeat(64))));
        assertEquals(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID,
            assertThrows(VisionRuntimeException.class, () -> handler.execute(context, payload())).code());
        verify(media).capture(any());
        verifyNoInteractions(oldReleases);
    }
}
