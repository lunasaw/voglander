package io.github.lunasaw.voglander.service.vision;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VisionTaskHandlerTest {
    private static final Instant TIME = Instant.parse("2026-12-03T09:00:00Z");
    private static final VisionObservation.Sample HIT = new VisionObservation.Sample(VisionObservation.Verdict.HIT, TIME,
        new VisionObservation.FrameBox(10, 20, 40, 60), "0123456789abcdef0123456789abcdef.jpg", null, 0, 0.9);

    @Test void recordsProgressAndKeepsNonHitsOutOfEvents() throws Exception {
        FixturePort port = new FixturePort();
        var handler = new VisionTaskHandler(port, (context, result) -> {});
        var context = new Context();
        var result = handler.execute(context, request());
        assertEquals(List.of(0L, 1L, 2L), context.progress);
        assertEquals(1, result.resultSummary().getIntValue("hits"));
        assertEquals(1, result.resultSummary().getIntValue("errors"));
        assertEquals(2, result.completionData().getJSONArray("results").size());
        var events = result.completionData().getJSONArray("observations");
        assertEquals(1, events.size());
        assertEquals("fixture-a", events.getJSONObject(0).getString("deviceId"));
        assertEquals(116.4, events.getJSONObject(0).getJSONObject("position").getDoubleValue("longitude"));
    }

    @Test void continuousMatchResamplesOnlyTheHitChannelWithinTheRound() throws Exception {
        var inspected = new ArrayList<String>();
        var port = new FixturePort() {
            @Override public List<VisionObservation.Sample> inspect(VisionTaskTemplate.Plan plan, Work work) {
                inspected.add(work.unitId());
                if (!work.unitId().equals("a")) return List.of(new VisionObservation.Sample(
                    VisionObservation.Verdict.MISS, TIME, null, null, null, 0, null));
                return List.of(new VisionObservation.Sample(HIT.verdict(), TIME.plusMillis(inspected.size() * 750),
                    HIT.box(), HIT.still(), null, 0, HIT.score()));
            }
        };
        var handler = new VisionTaskHandler(port, (ctx, data) -> {});
        var payload = request();
        payload.put("template", "CONTINUOUS_LIVE");
        var result = handler.execute(new Context(), payload);
        assertEquals(List.of("a", "a", "b"), inspected);
        assertEquals(2, result.resultSummary().getIntValue("hits"));
        assertEquals(1, result.resultSummary().getIntValue("priorityResamples"));
        assertEquals(2, result.completionData().getJSONArray("results").size());
    }

    @Test void cancelDuringCaptureNeverReturnsAnAdmissibleBatch() {
        var context = new Context();
        var port = new FixturePort() {
            @Override public List<VisionObservation.Sample> inspect(VisionTaskTemplate.Plan plan, Work work) {
                context.cancelled = true;
                return List.of(HIT);
            }
        };
        var handler = new VisionTaskHandler(port, (ctx, result) -> fail("cancelled batch was committed"));
        assertThrows(java.util.concurrent.CancellationException.class, () -> handler.execute(context, request()));
        assertEquals(List.of(0L), context.progress);
    }

    @Test void validatesStrictPayloadAndSyntheticIdentity() {
        var handler = new VisionTaskHandler(new FixturePort(), (ctx, result) -> {});
        var actor = new TaskCreateContext("USER", "42", null, null, null);
        handler.validate(actor, request());
        var invalid = request();
        invalid.put("url", "rtsp://example.org");
        assertThrows(RuntimeException.class, () -> handler.validate(actor, invalid));
        invalid.remove("url");
        invalid.put("subject", "unregistered");
        assertThrows(RuntimeException.class, () -> handler.validate(actor, invalid));
    }

    private JSONObject request() {
        return JSONObject.of("template", "SINGLE_LIVE", "detector", "SYNTHETIC_FACE", "subject", "amber", "payloadVersion", 1);
    }

    private static class FixturePort implements VisionTaskInput {
        @Override public List<Work> plan(VisionTaskTemplate.Plan plan) {
            return List.of(new Work("a", "fixture-a", "canal"), new Work("b", "fixture-b", "canal"));
        }
        @Override public List<VisionObservation.Sample> inspect(VisionTaskTemplate.Plan plan, Work work) throws IOException {
            if (work.unitId().equals("b")) throw new IOException("non-public failure");
            return List.of(HIT);
        }
        @Override public VisionObservation.Position positionAt(Work work, Instant instant) {
            return new VisionObservation.Position(116.4, 39.9);
        }
    }

    private static class Context implements LongTaskContext {
        private final List<Long> progress = new ArrayList<>();
        private boolean cancelled;
        @Override public String taskId() { return "task-a"; }
        @Override public String executionId() { return "execution-a"; }
        @Override public int attempt() { return 1; }
        @Override public TaskCancellationToken cancellationToken() {
            return new TaskCancellationToken() {
                @Override public boolean isCancellationRequested() { return cancelled; }
                @Override public void throwIfCancellationRequested() {
                    if (cancelled) throw new java.util.concurrent.CancellationException();
                }
            };
        }
        @Override public void reportProgress(long count, long total, String message) { progress.add(count); }
        @Override public boolean heartbeat() { return !cancelled; }
    }
}
