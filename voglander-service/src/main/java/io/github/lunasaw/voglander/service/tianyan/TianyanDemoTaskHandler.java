package io.github.lunasaw.voglander.service.tianyan;

import java.util.Set;

import com.alibaba.fastjson2.JSONObject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.service.task.TaskCompletionParticipant;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;

@Component
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class TianyanDemoTaskHandler implements LongTaskHandler {
    static final String TYPE="TIANYAN_DEMO";
    private final TianyanApplication application;

    public TianyanDemoTaskHandler(TianyanApplication application) {this.application=application;}

    @Override public String taskType() {return TYPE;}
    @Override public int payloadVersion() {return 1;}
    @Override public TaskCapabilities capabilities() {return new TaskCapabilities(false,true,false,false,false);}

    @Override public void validate(TaskCreateContext context,JSONObject payload) {
        String owner=payload.getString("ownerId"),id=payload.getString("parentId");
        if(!payload.keySet().equals(Set.of("ownerId","parentId","fence"))
            ||context==null||owner==null||!owner.equals(context.ownerId())||id==null||!id.matches("[a-f0-9]{32}")
            ||payload.getLongValue("fence")<=0) throw TianyanApplication.bad("演练运行窗无效");
        application.admit(owner);
    }

    @Override public TaskExecutionResult execute(LongTaskContext context,JSONObject payload) {
        context.cancellationToken().throwIfCancellationRequested();
        return new TaskExecutionResult(null,new JSONObject(),payload,null);
    }

    @Override public TaskCompletionParticipant completionParticipant() {
        return (ctx,data)->application.completeSample(data.getString("ownerId"),data.getString("parentId"),
            ctx.taskId(),data.getLongValue("fence"));
    }

    @Override public RetryDecision classify(Throwable failure,TaskAttemptContext context) {
        return RetryDecision.retryable("TIANYAN_DEMO_PERSISTENCE","演练观测暂不可用");
    }
}
