package io.github.lunasaw.voglander.service.vision;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.domain.task.TaskResultReference;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.client.service.task.TaskCompletionParticipant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;

/** Orchestrates exactly one claimed fixture scan; neither schedules work nor accesses worker transport directly. */
public class VisionTaskHandler implements LongTaskHandler {
    public static final String TYPE = "SYNTHETIC_VISION";
    private static final Set<String> ALLOWED_FIELDS = Set.of("template", "detector", "subject", "periodSeconds",
        "begin", "end", "payloadVersion");
    private static final int MAX_UNITS = 512;
    private static final int MAX_SAMPLES_PER_UNIT = 512;
    private static final int MAX_HITS_PER_BATCH = 8192;
    private final VisionTaskInput input;
    private final TaskCompletionParticipant completion;

    public VisionTaskHandler(VisionTaskInput input, TaskCompletionParticipant completion) {
        this.input = Objects.requireNonNull(input);
        this.completion = Objects.requireNonNull(completion);
    }

    @Override public String taskType() { return TYPE; }
    @Override public int payloadVersion() { return VisionTaskTemplate.PAYLOAD_VERSION; }
    @Override public TaskCapabilities capabilities() { return new TaskCapabilities(true, true, false, true, false); }
    @Override public TaskCompletionParticipant completionParticipant() { return completion; }

    @Override
    public void validate(TaskCreateContext context, JSONObject payload) {
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
        }
        parse(payload);
    }

    static VisionTaskTemplate.Plan parse(JSONObject payload) {
        try {
            if (payload == null || !ALLOWED_FIELDS.containsAll(payload.keySet())
                || payload.getIntValue("payloadVersion") != VisionTaskTemplate.PAYLOAD_VERSION) {
                throw new IllegalArgumentException("Payload version or fields");
            }
            return VisionTaskTemplate.valueOf(payload.getString("template")).plan(payload.getString("detector"),
                payload.getString("subject"), payload.getLong("periodSeconds"), instant(payload, "begin"),
                instant(payload, "end"), Instant.now());
        } catch (RuntimeException malformed) {
            throw new ServiceException(ServiceExceptionEnum.TASK_PAYLOAD_INVALID);
        }
    }

    private static Instant instant(JSONObject payload, String field) {
        String value = payload.getString(field);
        return value == null ? null : Instant.parse(value);
    }

    @Override
    public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) throws Exception {
        var plan = parse(payload);
        ensureClaim(context);
        var work = List.copyOf(input.plan(plan));
        if (work.size() > MAX_UNITS) throw new IllegalArgumentException("Too many fixture work units");
        ensureClaim(context);
        context.reportProgress(0, work.size(), "已选取演练数据");
        var observations = new LinkedHashMap<String, VisionObservation.Event>();
        var results = new ArrayList<JSONObject>(work.size());
        var units = new HashSet<String>();
        var liveChannels = new HashSet<List<String>>();
        int errors = 0;
        for (var unit : work) {
            if (!units.add(unit.unitId()) || plan.template() != VisionTaskTemplate.ARCHIVE
                && !liveChannels.add(List.of(unit.deviceId(), unit.channelId()))) {
                throw new IllegalArgumentException("Duplicate fixture work unit");
            }
            ensureClaim(context);
            VisionObservation.Verdict verdict;
            try {
                List<VisionObservation.Sample> samples = List.copyOf(input.inspect(plan, unit));
                ensureClaim(context);
                if (samples.size() > MAX_SAMPLES_PER_UNIT
                    || plan.template() != VisionTaskTemplate.ARCHIVE && samples.size() != 1) {
                    throw new IOException("Invalid fixture sample count");
                }
                verdict = VisionObservation.Verdict.MISS;
                for (var sample : samples) {
                    ensureClaim(context);
                    if (sample.verdict() == VisionObservation.Verdict.HIT) {
                        if (plan.template() == VisionTaskTemplate.ARCHIVE
                            && (sample.clip() == null || sample.occurredAt().isBefore(plan.begin())
                                || !sample.occurredAt().isBefore(plan.end()))) continue;
                        verdict = VisionObservation.Verdict.HIT;
                        var channel = new VisionObservation.Channel(unit.deviceId(), unit.channelId(),
                            input.positionAt(unit, sample.occurredAt()));
                        for (var hit : VisionObservation.from(context.taskId(), context.executionId(), channel, List.of(sample))) {
                            observations.putIfAbsent(hit.eventId(), hit);
                            if (observations.size() > MAX_HITS_PER_BATCH) throw new IllegalArgumentException("Too many fixture hits");
                        }
                    } else if (verdict != VisionObservation.Verdict.HIT
                        && sample.verdict() != VisionObservation.Verdict.MISS) {
                        verdict = sample.verdict();
                    }
                }
            } catch (IOException unavailable) {
                verdict = VisionObservation.Verdict.ERROR;
            }
            if (verdict == VisionObservation.Verdict.ERROR) errors++;
            results.add(JSONObject.of("unitId", unit.unitId(), "deviceId", unit.deviceId(), "channelId",
                unit.channelId(), "verdict", verdict.name()));
            context.reportProgress(results.size(), work.size(), "正在扫描演练数据");
        }
        ensureClaim(context);
        var summary = JSONObject.of("hits", observations.size(), "errors", errors, "processed", results.size(),
            "template", plan.template().name(), "detector", plan.detector().name(), "at", Instant.now().toEpochMilli(),
            "outcome", work.isEmpty() ? "NO_INPUT" : errors == 0 ? "COMPLETE" : errors == work.size() ? "FAILED" : "PARTIAL");
        var data = JSONObject.of("results", results, "observations",
            JSON.parseArray(JSON.toJSONString(observations.values())), "summary", summary);
        return new TaskExecutionResult(new TaskResultReference("VISION_BATCH", context.executionId()), summary, data, null);
    }

    private static void ensureClaim(LongTaskContext context) {
        context.cancellationToken().throwIfCancellationRequested();
        if (!context.heartbeat()) throw new CancellationException("Fixture execution claim no longer owned");
    }

    @Override
    public RetryDecision classify(Throwable throwable, TaskAttemptContext context) {
        return throwable instanceof IOException
            ? RetryDecision.retryable("VISION_SOURCE_UNAVAILABLE", "演练数据暂不可用")
            : RetryDecision.permanent("VISION_SCAN_FAILED", "演练检测未完成");
    }
}
