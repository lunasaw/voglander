package io.github.lunasaw.voglander.service.task;

import io.github.lunasaw.voglander.manager.manager.BizTaskManager;

/** Drains pending executions of stopped tasks. In-flight claims are left for the worker or lease recovery. */
final class BusinessTaskCancellationReconciler implements Runnable {
    private final BizTaskManager tasks;

    BusinessTaskCancellationReconciler(BizTaskManager tasks) {
        this.tasks = tasks;
    }

    @Override
    public void run() {
        for (String taskId : tasks.findCancellingTaskIds()) {
            tasks.reconcileCancellation(taskId);
        }
    }
}
