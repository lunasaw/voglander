package io.github.lunasaw.voglander.service.task;

import org.springframework.scheduling.annotation.Scheduled;

/** Drives the existing scheduler, claim dispatcher and lease recovery; remains off by default. */
final class BusinessTaskRuntime {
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
    }
}
