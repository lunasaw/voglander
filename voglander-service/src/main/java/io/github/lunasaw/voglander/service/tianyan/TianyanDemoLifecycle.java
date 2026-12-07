package io.github.lunasaw.voglander.service.tianyan;

import java.time.LocalDateTime;
import java.util.Set;

import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.enums.task.TaskStateEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore.Task;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;

/** Domain reconciliation only: all finite sampling attempts use the existing business task runtime. */
@Component
@ConditionalOnProperty(prefix = "voglander.tianyan", name = "enabled", havingValue = "true")
public class TianyanDemoLifecycle {
    private static final Logger LOG=LoggerFactory.getLogger(TianyanDemoLifecycle.class);
    private final TransactionTemplate tx;
    private final TianyanStore store;
    private final TianyanApplication application;
    private final TianyanActors actors;
    private final BizTaskCreateService create;
    private final BizTaskManager core;
    private final int period;

    public TianyanDemoLifecycle(TransactionTemplate tx,TianyanStore store,TianyanApplication application,TianyanActors actors,
                                BizTaskCreateService create,BizTaskManager core,
                                @Value("${voglander.tianyan.sample-period-seconds:5}") int period) {
        this.tx=tx;this.store=store;this.application=application;this.actors=actors;this.create=create;this.core=core;
        if(period<2||period>60) throw new IllegalArgumentException("Tianyan sample period must be 2–60 seconds");
        this.period=period;
    }

    @Scheduled(fixedDelayString = "${voglander.tianyan.reconcile-ms:1000}",initialDelayString = "${voglander.tianyan.reconcile-ms:1000}")
    public void reconcile() {
        application.publishNeighbors();
        for(var candidate:store.active()) {
            try {
                BizTaskDTO child=candidate.child()==null?null:child(candidate);
                if(child!=null&&!TaskStateEnum.valueOf(child.getState()).isTerminal()&&
                    (!actors.allows(candidate.owner())||"STOPPING".equals(candidate.state()))&&!"CANCELLING".equals(child.getState())) {
                    // Core cancel takes core-task locks, never while holding parent lock.
                    cancel(candidate,child);
                    continue;
                }
                tx.executeWithoutResult(s->reconcile(candidate,child));
            } catch(RuntimeException error) {
                LOG.warn("Tianyan reconciliation deferred: taskId={}, error={}",candidate.id(),error.getClass().getSimpleName());
            }
        }
    }

    private void reconcile(Task candidate,BizTaskDTO child) {
        store.lockActor(candidate.owner());
        var t=store.task(candidate.owner(),candidate.id());
        if(t==null||t.revision()!=candidate.revision()) return;
        long now=TianyanApplication.now();
        if(!actors.allows(t.owner()) && !t.state().equals("STOPPING")) {
            if(store.stopTask(t,now)) application.notifyTask(store.task(t.owner(),t.id()));
            return;
        }
        if(t.state().equals("STOPPING")) {
            if(child==null||TaskStateEnum.valueOf(child.getState()).isTerminal()) {
                if(store.clean(t,actors.allows(t.owner())?"STOPPED":"POLICY_REVOKED",now)) {
                    application.notifyTask(store.task(t.owner(),t.id()));
                }
            }
            return;
        }
        if(!actors.runtime()) return;
        if(t.child()==null) {
            LocalDateTime start=LocalDateTime.now().withNano(0).plusSeconds(1);
            // Small, finite work windows; parent remains active until stopped or revoked.
            LocalDateTime end=start.plusSeconds(period*60L-1);
            var payload=JSONObject.of("ownerId",t.owner(),"parentId",t.id(),"fence",t.fence());
            var cmd=new TaskCreateCommand(TianyanDemoTaskHandler.TYPE,"天眼 · 合成采样",null,"FIXED_RATE",start,end,
                (long)period,payload,1,null,null,null,"USER",t.owner(),null,"ty-window-"+t.id()+"-"+t.window(),2);
            var opened=create.create(cmd);
            if(!store.attachWindow(t,opened.getTaskId(),now)) throw new IllegalStateException("Parent window changed");
            application.notifyTask(store.task(t.owner(),t.id()));
        } else if(child==null||TaskStateEnum.valueOf(child.getState()).isTerminal()) {
            if(store.advanceWindow(t,now)) application.notifyTask(store.task(t.owner(),t.id()));
        }
    }

    private BizTaskDTO child(Task t) {
        var scope=BizTaskAccessScopeDTO.owner("USER",t.owner());
        scope.setAllowedTaskTypes(Set.of(TianyanDemoTaskHandler.TYPE));
        return core.getByTaskId(t.child(),scope);
    }

    private void cancel(Task t,BizTaskDTO child) {
        var command=new BizTaskCommandDTO();
        command.setTaskId(child.getTaskId());command.setExpectedVersion(child.getVersion());
        command.setCommand("CANCEL");command.setActorType("USER");command.setActorId(t.owner());
        core.cancel(command);
    }

    @Scheduled(fixedDelay=60_000L,initialDelay=60_000L)
    void pruneTransport() {
        long now=TianyanApplication.now();
        store.purgeGrants(now);
        store.purgeFeed(now-TianyanApplication.DAY);
    }
}
