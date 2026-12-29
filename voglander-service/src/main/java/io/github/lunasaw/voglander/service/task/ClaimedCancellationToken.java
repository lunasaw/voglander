package io.github.lunasaw.voglander.service.task;

import java.util.Objects;
import java.util.function.BooleanSupplier;

import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;

/** One token per claim. Only an exception emitted by this token identifies cooperative cancellation. */
public final class ClaimedCancellationToken implements TaskCancellationToken {
    private final BooleanSupplier requested;
    private final boolean cancellableImage;
    private ServiceException signal;

    ClaimedCancellationToken(BooleanSupplier requested, boolean cancellableImage) {
        this.requested = Objects.requireNonNull(requested, "cancellationRequested");
        this.cancellableImage = cancellableImage;
    }

    @Override
    public boolean isCancellationRequested() {
        return requested.getAsBoolean();
    }

    @Override
    public void throwIfCancellationRequested() {
        if (!isCancellationRequested()) return;
        var failure = new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT)
            .setDetailMessage("Task cancellation has been requested");
        if (cancellableImage) signal = failure;
        throw failure;
    }

    /** A matching status code, nested cause or failure thrown during polling is insufficient. */
    public static boolean isImageCancellation(LongTaskContext context, Throwable failure) {
        return failure != null && context instanceof ClaimedTaskContext
            && context.cancellationToken() instanceof ClaimedCancellationToken token && failure == token.signal;
    }

    public static boolean isCancellableTaskCancellation(LongTaskContext context, Throwable failure) {
        return isImageCancellation(context, failure);
    }
}
