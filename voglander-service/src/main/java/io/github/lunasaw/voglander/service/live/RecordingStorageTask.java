package io.github.lunasaw.voglander.service.live;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.manager.RecordingStorageManager;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.BusinessTaskContributor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.util.Assert;

@Component
@ConditionalOnProperty(name = {"voglander.recording-archives.enabled", "voglander.recording-storage.enabled",
    "voglander.recording-storage.automatic", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class RecordingStorageTask implements BusinessTaskContributor, LongTaskHandler {
    private final RecordingStorage storage;
    private final RecordingStorageManager policies;
    private final BizTaskCreateService tasks;
    private final TransactionOperations transactions;

    RecordingStorageTask(RecordingStorage storage, RecordingStorageManager policies, @Lazy BizTaskCreateService tasks,
                         TransactionOperations transactions) {
        this.storage = storage;
        this.policies = policies;
        this.tasks = tasks;
        this.transactions = transactions;
    }

    @Override public String taskType() { return TaskConstant.RECORDING_CLEANUP; }
    @Override public int payloadVersion() { return 1; }
    @Override public TaskCapabilities capabilities() { return TaskCapabilities.none(); }

    @Override
    public void submitDue() {
        long now = storage.now();
        long next = now + 300_000;
        for (var policy : policies.due(now)) {
            transactions.executeWithoutResult(status -> {
                if (!policies.submit(policy, now, next)) return;
                String key = "cleanup-" + policy.binding();
                var payload = JSONObject.of("binding", policy.binding(), "revision", policy.revision(), "slot", next);
                tasks.createResult(new TaskCreateCommand(taskType(), "录像存储清理", null, "ONCE", null, null, null,
                    payload, 1, key, taskType(), policy.binding(), "SYSTEM", "recording", null,
                    key + "-" + policy.revision() + "-" + next, 1));
            });
        }
    }

    @Override
    public void validate(TaskCreateContext context, JSONObject payload) {
        Assert.isTrue("SYSTEM".equals(context.ownerType()) && "recording".equals(context.ownerId())
            && context.organizationId() == null && taskType().equals(context.subjectType())
            && context.subjectId() != null && context.subjectId().matches("[a-f0-9]{64}")
            && payload != null && payload.size() == 3 && context.subjectId().equals(payload.get("binding"))
            && payload.getLongValue("revision") > 0 && payload.getLongValue("slot") > 0, "录像清理参数无效");
    }

    @Override
    public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) {
        storage.execute(payload.getString("binding"), payload.getLongValue("revision"), payload.getLongValue("slot"), () -> {
            context.cancellationToken().throwIfCancellationRequested();
            Assert.state(context.heartbeat(), "录像清理领取已过期");
        });
        return new TaskExecutionResult(null, null, JSONObject.of("revision", payload.getLongValue("revision")), null);
    }

    @Override
    public RetryDecision classify(Throwable failure, TaskAttemptContext context) {
        return RetryDecision.permanent("RECORDING_CLEANUP_FAILED", "录像清理未完成");
    }
}
