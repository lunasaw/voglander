package io.github.lunasaw.voglander.service.recording;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Claim;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Run;
import io.github.lunasaw.voglander.service.live.CaptureReferences.Owner;
import io.github.lunasaw.voglander.service.live.RecordingReference;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"voglander.recording-plans.enabled", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class RecordingPlanHandler implements LongTaskHandler {
    private final RecordingPlanManager plans;
    private final RecordingPlans service;
    private final RecordingPlans.OnvifSource onvif;
    private final RecordingReference live;
    private final PlanRecorder recorder;

    @Override public String taskType() { return TaskConstant.RECORDING_PLAN; }
    @Override public int payloadVersion() { return 1; }
    @Override public TaskCapabilities capabilities() { return TaskCapabilities.none(); }

    @Override
    public void validate(TaskCreateContext context, JSONObject payload) {
        Assert.isTrue("SYSTEM".equals(context.ownerType()) && "recording".equals(context.ownerId())
            && context.organizationId() == null && taskType().equals(context.subjectType())
            && payload != null && payload.size() == 2 && payload.getLongValue("planId") > 0
            && payload.getLongValue("revision") > 0 && payload.getString("planId").equals(context.subjectId()), "录像计划参数无效");
    }

    @Override
    public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) {
        long id = payload.getLongValue("planId");
        long revision = payload.getLongValue("revision");
        checkpoint(context);
        Claim claim = plans.claim(id, revision, now());
        if (claim != null) {
            try {
                reconcile(context, claim);
            } catch (RuntimeException failure) {
                // Preserve the exact generation on unknown remote results. A future tick must prove its state.
                var current = plans.get(id);
                plans.mark(claim, current.runId(), "FAILED", now(), true);
                throw new IllegalStateException("录像计划未确认");
            }
        }
        return new TaskExecutionResult(null, null, JSONObject.of("planId", id, "revision", revision), null);
    }

    private void reconcile(LongTaskContext context, Claim claim) {
        var plan = claim.plan();
        var run = plan.runId() == null ? null : plans.run(plan.runId());
        if (run != null && run.planId() != plan.id()) throw new IllegalStateException("录像归属不符");
        if (!desired(claim)) {
            finish(context, claim, run, false);
            return;
        }
        try {
            service.authorize(plan.source());
            if (run != null || !plan.source().onvif()) {
                String node = service.check(plan.source());
                if (run != null && plan.source().onvif() && !java.util.Objects.equals(node, run.node())) {
                    throw new RecordingPlans.Denied();
                }
            }
        } catch (RuntimeException denied) {
            finish(context, claim, run, true);
            return;
        }
        if (run == null) {
            run = start(context, claim);
        } else {
            // Recover a confirmed proxy even if the previous worker died before persisting RECORDING.
            if (!"STOPPING".equals(plan.state()) && recorder.recording(run, plan.source())
                    && (plan.source().onvif() || live.renew(run.liveId(), run.acquisition(), owner(run.id())))) {
                checkpoint(context);
            } else {
                finish(context, claim, run, true);
                return;
            }
        }
        if (desired(claim)) {
            plans.mark(claim, run.id(), "RECORDING", now(), true);
        } else {
            finish(context, claim, run, false);
        }
    }

    private Run start(LongTaskContext context, Claim claim) {
        var plan = claim.plan();
        var source = plan.source();
        String id = plans.begin(claim, now());
        String url;
        if (source.onvif()) {
            var feed = onvif.connect(source.deviceId(), source.channelId());
            plans.bind(claim, recorder.identify(plan.id(), source, id, feed.node(), null, null), now());
            url = feed.url();
        } else {
            var dto = new LiveStartDTO();
            dto.setDeviceId(source.deviceId());
            dto.setChannelId(source.channelId());
            dto.setProtocol("RTSP");
            var play = live.acquire(dto, owner(id), receipt -> plans.bind(claim, recorder.identify(plan.id(), source, id,
                receipt.node(), receipt.streamId(), receipt.acquisition()), now()));
            url = play.getPlayUrls().getRtsp();
        }
        checkpoint(context);
        var run = plans.run(id);
        recorder.ensureFree(run, source);
        if (!desired(claim)) return run;
        service.authorize(source);
        plans.ownProxy(claim, id, now());
        run = plans.run(id);
        recorder.start(run, source, url);
        checkpoint(context);
        return run;
    }

    private void finish(LongTaskContext context, Claim claim, Run run, boolean failed) {
        if (run != null) {
            checkpoint(context);
            plans.mark(claim, run.id(), "STOPPING", now(), false);
            recorder.stop(run, claim.plan().source());
            if (run.liveId() != null) live.release(run.liveId(), run.acquisition(), owner(run.id()));
        }
        plans.end(claim, run == null ? null : run.id(), now(), failed);
    }

    private boolean desired(Claim claim) {
        var latest = plans.get(claim.plan().id());
        return latest.revision() == claim.plan().revision() && RecordingPlans.active(latest.window(), service.now());
    }

    private Owner owner(String run) {
        return new Owner("recording-plan", run, 1);
    }

    private long now() { return service.now().toEpochMilli(); }

    private void checkpoint(LongTaskContext context) {
        context.cancellationToken().throwIfCancellationRequested();
        if (!context.heartbeat()) throw new IllegalStateException("录像任务已过期");
    }

    @Override
    public RetryDecision classify(Throwable failure, TaskAttemptContext context) {
        return RetryDecision.permanent("RECORDING_PLAN_FAILED", "录像计划执行失败");
    }
}
