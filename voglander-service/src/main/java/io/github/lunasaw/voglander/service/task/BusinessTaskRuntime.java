package io.github.lunasaw.voglander.service.task;

import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;

/** Drives the existing scheduler, claim dispatcher and lease recovery; remains off by default. */
@Slf4j
final class BusinessTaskRuntime {
    private List<BusinessTaskContributor> contributors = List.of();

    @Autowired(required = false)
    void attach(List<BusinessTaskContributor> contributors) {
        this.contributors = List.copyOf(contributors);
    }

    private final Runnable recover;
    private final Runnable cancel;
    private final Runnable schedule;
    private final Runnable dispatch;

    BusinessTaskRuntime(Runnable recover, Runnable cancel, Runnable schedule, Runnable dispatch) {
        this.recover = recover;
        this.cancel = cancel;
        this.schedule = schedule;
        this.dispatch = dispatch;
    }

    @Scheduled(fixedDelayString = "${voglander.task.poll-ms:1000}")
    public void tick() {
        recover.run();
        cancel.run();
        schedule.run();
        dispatch.run();
        for (BusinessTaskContributor contributor : contributors) {
            try {
                contributor.submitDue();
            } catch (RuntimeException failure) {
                log.warn("业务任务投递失败，下一轮重试 type={}", failure.getClass().getSimpleName());
            }
        }
    }
}
