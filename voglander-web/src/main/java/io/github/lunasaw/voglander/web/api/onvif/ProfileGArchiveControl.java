package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.ArchiveControl;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One worker, one RTSP session. stdout is reserved for FLV, never for control replies. */
final class ProfileGArchiveControl implements ArchiveControl {
    private static final int DEADLINE_SECONDS = 3;
    private final List<Process> pipeline;
    private final AtomicBoolean released = new AtomicBoolean();
    private final long duration;
    private final Runnable release;
    private final Executor io;
    private volatile boolean closed;
    private Pending last;
    private volatile boolean running;

    private record Pending(long sequence, Action command, CompletableFuture<Result> result) {}

    ProfileGArchiveControl(List<Process> pipeline, long duration, Runnable release, Executor io) {
        this.pipeline = List.copyOf(pipeline);
        this.duration = duration;
        this.release = release;
        this.io = io;
    }

    static boolean initialize(Process worker, byte[] settings, boolean enabled) throws IOException, InterruptedException {
        if (settings.length > 8192) throw new IOException("Archive settings exceed the worker limit");
        boolean negotiated = enabled && "PROFILE-G/1".equals(readLine(worker, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
        var pipe = worker.getOutputStream();
        pipe.write(settings);
        if (negotiated) {
            pipe.write('\n');
            pipe.flush();
        } else {
            // Legacy workers read the original document to EOF.
            pipe.close();
        }
        return negotiated;
    }

    static boolean supported(Process worker) throws IOException, InterruptedException {
        // The device's capability result precedes the first video packet.
        return "CONTROL".equals(readLine(worker, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)));
    }

    @Override public long durationSeconds() { return duration; }
    @Override public boolean active() { return !closed && pipeline.stream().allMatch(Process::isAlive); }

    @Override public synchronized CompletableFuture<Result> execute(long sipCseq, Action command) {
        if (!active()) return CompletableFuture.completedFuture(Result.EXPIRED);
        if (last != null) {
            if (sipCseq == last.sequence && command.equals(last.command)) return last.result;
            if (sipCseq <= last.sequence) return CompletableFuture.completedFuture(Result.REJECTED);
            if (running || !last.result.isDone()) return CompletableFuture.completedFuture(Result.BUSY);
        }
        Pending action = new Pending(sipCseq, command, new CompletableFuture<>());
        last = action;
        running = true;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        action.result.completeOnTimeout(Result.REJECTED, DEADLINE_SECONDS, TimeUnit.SECONDS);
        try {
            io.execute(() -> {
                Result result;
                try {
                    result = action.result.isDone() || !active() || System.nanoTime() - deadline >= 0
                        ? Result.REJECTED : exchange(action.sequence, action.command, deadline);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    result = Result.REJECTED;
                } catch (IOException | RuntimeException ex) {
                    result = Result.REJECTED;
                } finally {
                    running = false;
                }
                action.result.complete(active() ? result : Result.EXPIRED);
            });
        } catch (RejectedExecutionException ex) {
            running = false;
            action.result.complete(Result.BUSY);
        }
        return action.result;
    }

    private Result exchange(long sequence, Action command, long deadline) throws IOException, InterruptedException {
        String value;
        if (command instanceof Pause) value = "PAUSE";
        else if (command instanceof Resume) value = "RESUME";
        else if (command instanceof Seek seek) value = "SEEK " + seek.from() + " " + seek.to();
        else if (command instanceof Speed speed) value = "SPEED " + speed.scale();
        else return Result.REJECTED;
        var worker = pipeline.get(0);
        var input = worker.getOutputStream();
        input.write((sequence + " " + value + "\n").getBytes(StandardCharsets.US_ASCII));
        input.flush();
        String line;
        while ((line = readLine(worker, deadline)) != null) {
            int delimiter = line.indexOf(' ');
            if (delimiter <= 0) return Result.REJECTED;
            long id = Long.parseLong(line.substring(0, delimiter));
            if (id < sequence) continue;
            if (id != sequence) return Result.REJECTED;
            return switch (line.substring(delimiter + 1)) {
                case "OK" -> Result.APPLIED;
                case "UNSUPPORTED" -> Result.UNSUPPORTED;
                default -> Result.REJECTED;
            };
        }
        return Result.REJECTED;
    }

    private static String readLine(Process process, long deadline) throws IOException, InterruptedException {
        var output = process.getErrorStream();
        var line = new StringBuilder();
        while (process.isAlive() && System.nanoTime() - deadline < 0 && line.length() < 96) {
            if (output.available() == 0) {
                Thread.sleep(10);
                continue;
            }
            int ch = output.read();
            if (ch == '\n') return line.toString();
            if (ch < 32 || ch > 126) return null;
            line.append((char) ch);
        }
        return null;
    }

    @Override public void cancel() {
        Pending pending;
        synchronized (this) {
            if (closed) return;
            closed = true;
            pending = last;
        }
        if (pending != null) pending.result.complete(Result.EXPIRED);
    }

    @Override public void run() {
        cancel();
        if (released.compareAndSet(false, true)) release.run();
    }
}
