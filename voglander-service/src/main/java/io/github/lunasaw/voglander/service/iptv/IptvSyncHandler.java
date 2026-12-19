package io.github.lunasaw.voglander.service.iptv;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.client.service.task.TaskCompletionParticipant;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Claim;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Detail;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"iptv.api.enable", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class IptvSyncHandler implements LongTaskHandler {
    private final IptvSnapshotLoader loader;
    private final IptvSyncManager writer;
    private final IptvSyncLogManager logs;

    @Override
    public String taskType() {
        return TaskConstant.IPTV_SYNC;
    }

    @Override
    public int payloadVersion() {
        return 1;
    }

    @Override
    public TaskCapabilities capabilities() {
        return TaskCapabilities.none();
    }

    @Override
    public void validate(TaskCreateContext context, JSONObject payload) {
        boolean scheduled = "SYSTEM".equals(context.ownerType()) && "iptv".equals(context.ownerId());
        boolean manual = "USER".equals(context.ownerType()) && "1".equals(context.ownerId());
        Assert.isTrue((scheduled || manual) && context.organizationId() == null
            && "IPTV".equals(context.subjectType()) && "catalog".equals(context.subjectId()), "同步主体无效");
        mode(payload);
    }

    @Override
    public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) {
        var claim = new Claim(context.taskId(), context.executionId(), context.attempt(), mode(payload));
        var attempt = new IptvSnapshotLoader.Attempt(context, () -> logs.owns(claim));
        var snapshot = loader.load(attempt);
        if (!snapshot.channels().isEmpty()) {
            apply(attempt, snapshot.detail("channels"),
                () -> writer.channels(claim, snapshot.channels(), snapshot.details()));
        }
        for (Dimension dimension : Dimension.values()) {
            var input = snapshot.dictionary(dimension);
            if (!input.isEmpty()) {
                apply(attempt, snapshot.detail(dimension.endpoint()),
                    () -> writer.dictionary(claim, dimension, input, snapshot.details()));
            }
        }
        attempt.checkpoint();
        if (snapshot.failed()) {
            logs.fail(claim, snapshot.details());
            throw new IllegalStateException("同步未全部完成");
        }
        return new TaskExecutionResult(null, null, JSONObject.of("mode", claim.mode().name()), null);
    }

    private void apply(IptvSnapshotLoader.Attempt attempt, Detail detail, Runnable action) {
        attempt.checkpoint();
        try {
            action.run();
        } catch (RuntimeException ex) {
            // A persistence exception can include raw values and SQL. Expose only the group and failure class.
            log.error("IPTV 分组事务失败 endpoint={}, errorType={}", detail.getEndpoint(), ex.getClass().getSimpleName());
            detail.fail("目录写入失败，保留原数据");
        }
    }

    private Mode mode(JSONObject payload) {
        Assert.isTrue(payload != null && payload.size() == 1 && payload.get("mode") instanceof String, "同步参数无效");
        return Mode.valueOf(payload.getString("mode"));
    }

    @Override
    public TaskCompletionParticipant completionParticipant() {
        return (context, data) -> logs.complete(new Claim(context.taskId(), context.executionId(), context.attempt(),
            mode(data)));
    }

    @Override
    public RetryDecision classify(Throwable throwable, TaskAttemptContext context) {
        return RetryDecision.permanent("IPTV_SYNC_FAILED", "同步未全部完成");
    }
}
