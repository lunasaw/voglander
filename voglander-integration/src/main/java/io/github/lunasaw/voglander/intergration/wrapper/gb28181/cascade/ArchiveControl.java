package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.util.concurrent.CompletionStage;

/**
 * Optional controls owned by the exact archive stream. Running this handle releases the stream.
 * A successful result means the in-session device reply matched the requested command.
 */
public interface ArchiveControl extends Runnable {
    enum Result { APPLIED, UNSUPPORTED, REJECTED, EXPIRED, BUSY }
    sealed interface Action permits Pause, Resume, Seek, Speed {}
    record Pause() implements Action {}
    record Resume() implements Action {}
    record Seek(long from, long to) implements Action {}
    record Speed(double scale) implements Action {}

    long durationSeconds();
    boolean active();
    /** Fence in-flight commands immediately, before potentially blocking relay shutdown. */
    void cancel();
    CompletionStage<Result> execute(long sipCseq, Action command);
}
