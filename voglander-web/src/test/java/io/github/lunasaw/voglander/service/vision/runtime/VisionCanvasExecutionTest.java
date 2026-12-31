package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionEventReporterNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionPersonConfidenceNodeExecutor;

class VisionCanvasExecutionTest extends VisionCanvasSupport {
    private void validate(String variant) throws Exception {
        save("saveCanvas" + variant);
        read(CANVAS, draft, "draftCanvas" + (variant.isEmpty() ? "Saved" : variant));
        action(VALIDATE, 2, "validateDraft");
        read(CANVAS, draft, "draftCanvas" + variant + "Validated");
    }

    private void trial(int version, String variant) throws Exception {
        var result = action(TRIAL, version, "trialCanvas" + variant);
        assertEquals(CanonicalJsonHasher.sha256(store.get(1, draft).graphJson()),
            result.getJSONObject("trial").getString("graphSha256"));
        read(DETAIL, draft, "detailCanvas" + variant);
        read(CANVAS, draft, "draftCanvas" + variant);
        assertTrue(jobs.size() >= 3);
        for (var job : jobs) assertEquals(data("saveCanvas", "POST", CANVAS)
            .getJSONArray("nodes").getJSONObject(2).getJSONObject("config"), JSON.parseObject(JSON.toJSONString(job.params())));
    }

    private void publish(int version, String variant) throws Exception {
        var key = "publishCanvas" + variant;
        var result = exchange(write(PUBLISH, JSONObject.of("expectedVersion", version)), 1, 200);
        assertTrue(current.matches("vrel_[0-9a-f]{32}"));
        bind(data(key, "POST", PUBLISH).getString("publishedReleaseId"), current);
        assertEquals(expected(key, "POST", PUBLISH), result);
        action(PUBLISH, version, key);
        read(DETAIL, draft, "detailCanvasPublished" + variant);
        read(CANVAS, draft, "draftCanvasPublished" + variant);
        read(RELEASE, current, "releaseCanvasV2");
        read(RELEASE, initial, "releaseCanvas");
        check(get(DRAFTS), 1, "draftsCanvasPublished", "GET", DRAFTS);
        check(get(ROOT), 1, "templatesAdminFullV2", "GET", ROOT);
        assertEquals(2, revisions.size());
    }

    @Test
    void publishesActualFiveStepPlanAndReplaysWithoutChangingFourStepHistory() throws Exception {
        var original = revisions.get(initial);
        var builtin = new OrchestrationCompiler().compile(VisionTemplateGraph.BUILTIN);
        assertEquals("51489da4eea1b6946bec81f28db822ba95d623722296b6db725ef9f6ce209b28", original.graphSha());
        assertEquals(builtin.graphSha256(), original.graphSha());
        assertEquals(builtin.planSha256(), original.planSha());
        validate("");
        trial(3, "Passed");
        publish(4, "");
        assertEquals(original, revisions.get(initial));
        assertEquals(current, access.publish(1).releaseId());
        var again = input("saveCanvas");
        again.put("expectedVersion", 5);
        check(write(CANVAS, again), 1, "saveCanvas409", "POST", CANVAS);
        read(CANVAS, draft, "draftCanvasPublished");
        var replay = data("upgradeDraft", "POST", DRAFTS);
        replay.keySet().retainAll(Set.of("mode", "sourceReleaseId"));
        replay.put("idempotencyKey", "upgradeDraft");
        assertEquals(expected("detailCanvasPublished", "GET", DETAIL), exchange(write(DRAFTS, replay), 1, 200));
        replay.put("idempotencyKey", "stale-source");
        check(write(DRAFTS, replay), 1, "copyDraft409", "POST", DRAFTS);
        for (var mode : List.of("Copy", "Upgrade")) {
            String id = create(mode.toLowerCase(java.util.Locale.ROOT) + "CanvasV2");
            read(CANVAS, id, "draftCanvas" + mode);
            read(DETAIL, id, "detailCanvas" + mode);
        }
        var low = data("previewLow", "POST", PREVIEW);
        try (var runtime = new VisionPipelineFrameRuntime(List.of(source("zlm.getSnap", Map.of()),
            source("image.asset.store", Map.of("imageAssetRef", "frame")),
            source("yolo.person", Map.of("hasPerson", low.get("hasPerson"), "confidence", low.get("confidence"),
                "imageAssetRef", "frame", "observedAt", Instant.EPOCH.toString())),
            new VisionPersonConfidenceNodeExecutor(), new VisionEventReporterNodeExecutor()))) {
            execute(runtime, initial, "previewLow", List.of("snap", "asset", "person", "publishEvent"));
            execute(runtime, current, "previewFiltered", List.of("snap", "asset", "person", "confidence", "publishEvent"));
        }
    }

    @Test
    void absenceCannotBecomePresenceAndInvalidScoresRemainFailures() {
        var filter = new VisionPersonConfidenceNodeExecutor();
        var config = input("saveCanvas").getJSONArray("nodes").getJSONObject(3).getJSONObject("config");
        var low = data("previewLow", "POST", PREVIEW);
        var boundary = data("previewBoundary", "POST", PREVIEW);
        var observed = Map.<String, Object>of("hasPerson", false, "confidence", boundary.get("confidence"));
        assertEquals(false, filter.execute(null, new VisionNodeInput(observed, config)).value("hasPerson"));
        for (Object score : List.of(-1, 2, Double.NaN, Double.POSITIVE_INFINITY, "unknown")) {
            var invalid = new VisionNodeInput(Map.of("hasPerson", low.get("hasPerson"), "confidence", score), config);
            assertFalse(filter.execute(null, invalid).success());
        }
        assertFalse(filter.execute(null, VisionNodeInput.empty()).success());
    }

    private static VisionNodeExecutor source(String kind, Map<String, Object> values) {
        return new VisionNodeExecutor() {
            @Override public String kind() { return kind; }
            @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
                return VisionNodeResult.success(values);
            }
        };
    }

    private void execute(VisionPipelineFrameRuntime runtime, String release, String key, List<String> steps) {
        var row = revisions.get(release);
        var plan = releases.resolve(release, row.graphSha(), row.planSha());
        var context = new VisionNodeExecutionContext("task", "run", 1, "frame", Instant.EPOCH,
            new VisionNodeExecutionContext.Source(deviceId, channelId),
            new VisionNodeExecutionContext.Orchestration(release, row.graphSha()), 1, Set.of());
        var frame = runtime.execute(plan, context);
        assertEquals(steps, plan.nodes().stream().map(node -> node.id()).toList());
        assertEquals(Set.copyOf(steps), frame.nodeOutputs().keySet());
        assertEquals(data(key, "POST", PREVIEW).get("hasPerson"), frame.output().get("hasPerson"));
        assertEquals(data(key, "POST", PREVIEW).get("confidence"), frame.output().get("confidence"));
        assertEquals("frame", frame.output().get("imageAssetRef"));
        assertEquals(Instant.EPOCH.toString(), frame.output().get("observedAt"));
    }

    @Test
    void trialFailureInvalidatesProofAndRequiresRevalidationAfterRepair() throws Exception {
        validate("Strict");
        trial(3, "Filtered");
        action(PUBLISH, 4, "publishDraft409");
        save("saveCanvasAfterTrial");
        read(CANVAS, draft, "draftCanvasAfterTrial");
        read(DETAIL, draft, "detailCanvasAfterTrial");
        assertNull(store.get(1, draft).trialDigest());
        assertNull(store.get(1, draft).validationDigest());
        action(TRIAL, 5, "trialDraft409");
        action(VALIDATE, 5, "validateCanvasRecovered");
        read(CANVAS, draft, "draftCanvasRevalidated");
        trial(6, "Recovered");
        publish(7, "Recovered");
    }

    @Test
    void sampleOrPinChangeCannotPromoteAnOldProof() throws Exception {
        validate("");
        trial(3, "Passed");
        var file = samples.resolve("person.jpg");
        byte[] bytes = Files.readAllBytes(file);
        Files.write(file, Files.readAllBytes(samples.resolve("empty.jpg")));
        action(PUBLISH, 4, "publishDraft409");
        Files.write(file, bytes);
        when(contracts.pin(anyString())).thenReturn(null);
        action(PUBLISH, 4, "publishDraft409");
        read(CANVAS, draft, "draftCanvasPassed");
        assertEquals(initial, current);
    }

    private JSONObject startRequest(JSONObject camera, String key) {
        return JSONObject.of("releaseId", initial, "deviceId", camera.get("deviceId"),
            "channelId", camera.get("channelId"), "idempotencyKey", key);
    }

    private String start(JSONObject request, long actor, String key) throws Exception {
        var response = exchange(write(TASKS, request), actor, 200);
        var task = response.getJSONObject("data").getString("taskId");
        assertTrue(task.matches("btask_vp_[a-f0-9]{32}"));
        bind(data(key, "POST", TASKS).getString("taskId"), task);
        assertEquals(expected(key, "POST", TASKS), response);
        var row = tasks.rows.get(task);
        var source = revisions.get(request.getString("releaseId"));
        assertEquals(source.releaseId(), row.getReleaseId());
        assertEquals(source.graphSha(), row.getReleaseSha256());
        assertEquals(source.planSha(), row.getPlanSha256());
        assertEquals(request.get("channelId"), row.getChannelId());
        assertEquals(request.get("deviceId"), row.getDeviceId());
        return task;
    }

    @Test
    void twoOnlineChannelsRetryIndependentlyAndKeepTheirOriginalPlans() throws Exception {
        check(get(CHANNELS, initial), 1, "channelsArrange", "GET", CHANNELS);
        var cameras = expected("channelsArrange", "GET", CHANNELS).getJSONArray("data");
        var first = startRequest(cameras.getJSONObject(0), "start");
        var second = startRequest(cameras.getJSONObject(1), "startSecond");
        var offline = startRequest(cameras.getJSONObject(2), "offline");
        var firstTask = start(first, 1, "start");
        check(write(TASKS, offline), 1, "start409", "POST", TASKS);
        var secondTask = start(second, 1, "startSecond");
        assertNotEquals(firstTask, secondTask);
        check(write(TASKS, second), 1, "startSecond", "POST", TASKS);
        check(write(TASKS, startRequest(cameras.getJSONObject(1), "start")), 1, "start409", "POST", TASKS);
        check(write(TASKS, startRequest(cameras.getJSONObject(0), "reuse")), 1, "start", "POST", TASKS);
        validate("");
        trial(3, "Passed");
        publish(4, "");
        check(write(TASKS, first), 1, "start", "POST", TASKS);
        check(write(TASKS, startRequest(cameras.getJSONObject(0), "new")), 1, "start403", "POST", TASKS);
        assertEquals(2, tasks.commands.size());
        for (var command : tasks.commands.values()) {
            var binding = pipeline.verify(command.ownerId(), command.payload());
            assertEquals(initial, binding.binding().release());
            assertEquals(4, binding.plan().nodes().size());
        }
    }

    @Test
    void previewAndVersionGrantsFollowExactlyTheSelectedRelease() throws Exception {
        var request = JSONObject.of("deviceId", deviceId, "channelId", channelId, "releaseId", initial);
        when(templates.useGrant(31, initial, deviceId, channelId)).thenReturn("prior");
        var grants = new ArrayList<VisionTemplateMapper.Assignment>();
        var initialGrants = expected("grantsInitial", "GET", GRANTS).getJSONArray("data");
        for (int i = 0; i < initialGrants.size(); i++) {
            var row = initialGrants.getJSONObject(i);
            grants.add(new VisionTemplateMapper.Assignment(row.getLongValue("userId"), row.getString("deviceId"),
                row.getString("channelId"), row.getBooleanValue("canUse"), row.getBooleanValue("canReview")));
        }
        when(templates.grants(initial)).thenReturn(grants);
        check(get(GRANTS, initial), 1, "grantsInitial", "GET", GRANTS);
        validate("");
        trial(3, "Passed");
        preview(request, "previewLow");
        publish(4, "");
        check(get(GRANTS, initial), 1, "grantsInitial", "GET", GRANTS);
        check(get(GRANTS, current), 1, "grantsCanvasV2", "GET", GRANTS);
        when(templates.catalog(31)).thenReturn(List.of(new VisionTemplateMapper.Entry(VisionTemplateGraph.OFFICIAL,
            initial, 1, false, true, false, revisions.get(initial).graph())));
        check(get(ROOT), 31, "templatesHistoryUse", "GET", ROOT);
        check(write(PREVIEW, request), 31, "preview403", "POST", PREVIEW);
        assertEquals("prior", access.requireUse(31, initial, deviceId, channelId));
        request.put("releaseId", current);
        check(write(PREVIEW, request), 31, "preview403", "POST", PREVIEW);
        var start = startRequest(camera, "new");
        start.put("releaseId", current);
        check(write(TASKS, start), 31, "start403", "POST", TASKS);
        when(templates.useGrant(31, current, deviceId, channelId)).thenReturn("new");
        String id = start(start, 31, "start");
        assertEquals(5, pipeline.verify("31", tasks.commands.get(id).payload()).plan().nodes().size());
        preview(request, "previewFiltered");
        preview(request, "previewBoundary");
        when(templates.useGrant(31, current, deviceId, channelId)).thenReturn(null);
        check(write(TASKS, start), 31, "start403", "POST", TASKS);
        assertThrows(VisionRuntimeException.class, () -> pipeline.verify("31", tasks.commands.get(id).payload()));
        check(write(PREVIEW, request), 31, "preview403", "POST", PREVIEW);
    }

    private void preview(JSONObject request, String key) throws Exception {
        var sample = expected(key, "POST", PREVIEW);
        var expected = sample.getJSONObject("data");
        score = expected.getDoubleValue("confidence");
        var response = exchange(write(PREVIEW, request), 31, 200);
        var actual = response.getJSONObject("data");
        assertTrue(actual.getLongValue("observedTime") > 0);
        assertTrue(actual.getLongValue("elapsedMs") >= 0);
        for (String field : List.of("observedTime", "elapsedMs")) expected.put(field, actual.get(field));
        assertEquals(sample, response);
    }
}
