package io.github.lunasaw.voglander.service.recording;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.BusinessTaskContributor;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"voglander.recording-plans.enabled", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class RecordingPlanDispatcher implements BusinessTaskContributor {
    private final RecordingPlanManager plans;
    private final RecordingPlans service;
    private final BizTaskCreateService tasks;
    private final TransactionOperations transactions;

    /** Only the winner of the due-slot CAS submits an ONCE task. No missed windows are backfilled. */
    @Override
    public void submitDue() {
        var now = service.now();
        long next = (now.toEpochMilli() / 60_000 + 1) * 60_000;
        for (var plan : plans.due(now.toEpochMilli())) {
            boolean work = !"STOPPED".equals(plan.state()) || RecordingPlans.active(plan.window(), now);
            if (!work) {
                plans.advance(plan, next);
                continue;
            }
            transactions.executeWithoutResult(status -> {
                if (!plans.advance(plan, next)) return;
                String key = "plan-" + plan.id() + "-" + plan.revision() + "-" + plan.nextDue();
                var payload = JSONObject.of("planId", plan.id(), "revision", plan.revision());
                tasks.createResult(new TaskCreateCommand(TaskConstant.RECORDING_PLAN, "录像计划", null, "ONCE",
                    null, null, null, payload, 1, "plan-" + plan.id(), TaskConstant.RECORDING_PLAN, Long.toString(plan.id()),
                    "SYSTEM", "recording", null, key, 1));
            });
        }
    }
}
