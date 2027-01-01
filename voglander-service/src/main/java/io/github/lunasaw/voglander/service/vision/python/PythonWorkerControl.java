package io.github.lunasaw.voglander.service.vision.python;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;

/** One predictor per local supervisor. Commands, normal jobs and timeout cleanup share its ownership. */
public final class PythonWorkerControl {
    public record Snapshot(long generation, String revision, boolean ready, boolean stopped,
                           boolean busy, String error) { }

    public static final class Busy extends RuntimeException { }
    public static final class Unavailable extends RuntimeException { }

    private final PythonRuntimeSupervisor supervisor;
    final ReentrantLock predictor = new ReentrantLock(true);
    private volatile Snapshot last = new Snapshot(0, newRevision(), false, false, false, null);
    private TrustedPlugin owner;

    PythonWorkerControl(PythonRuntimeSupervisor supervisor) {
        this.supervisor = supervisor;
    }

    public <T> T exclusive(Supplier<T> action) {
        try {
            if (!predictor.tryLock(200, TimeUnit.MILLISECONDS)) throw new Busy();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Busy();
        }
        try {
            return action.get();
        } finally {
            predictor.unlock();
        }
    }

    /** Never wait behind a slow transport just to render an instance. A busy view cannot authorize writes. */
    public Snapshot snapshot(TrustedPlugin binding) {
        if (!predictor.tryLock()) {
            Snapshot state = last;
            return new Snapshot(state.generation(), state.revision(), state.ready(), state.stopped(), true, state.error());
        }
        try {
            requireOwner(binding);
            boolean ready = ready(binding.pin());
            if (last.ready() != ready) {
                if (ready) owner = binding;
                String error = last.stopped() && "WORKER_STOP_FAILED".equals(last.error())
                    ? last.error() : ready ? null : "WORKER_NOT_READY";
                update(ready, last.stopped(), error);
            }
            return last;
        } finally {
            predictor.unlock();
        }
    }

    private boolean ready(PluginPin pin) {
        try {
            return supervisor.isReady(pin);
        } catch (RuntimeException unavailable) {
            throw new Unavailable();
        }
    }

    private void requireOwner(TrustedPlugin binding) {
        if (!predictor.isHeldByCurrentThread()) throw new IllegalStateException("Predictor ownership required");
        if (owner != null && !owner.equals(binding)
            || supervisor instanceof LocalPythonRuntimeSupervisor local && !local.matchesOrIdle(binding.pin())) {
            throw new Unavailable();
        }
    }

    /** Must be called in the same critical section as stale-version and authority checks. */
    public Snapshot change(TrustedPlugin binding, boolean stop, boolean start) {
        requireOwner(binding);
        if (stop) {
            // Close admission before teardown. Even a failed teardown must not enable a new automatic launch.
            update(last.ready(), true, null);
            try {
                supervisor.stop(binding.pin());
                if (ready(binding.pin())) {
                    update(true, true, "WORKER_STOP_FAILED");
                    return last;
                }
                update(false, true, null);
            } catch (RuntimeException failure) {
                // Cleanup can throw after the process already exited. Preserve which phase failed.
                boolean running = last.ready();
                try {
                    running = ready(binding.pin());
                } catch (Unavailable unknown) {
                    // Keep the last observation and the admission fence until another successful probe.
                }
                update(running, true, "WORKER_STOP_FAILED");
                return last;
            }
        }
        if (start) launch(binding);
        return last;
    }

    boolean ensureStarted(TrustedPlugin binding, Runnable beforeLaunch) {
        requireOwner(binding);
        if (last.stopped()) return false;
        var observed = snapshot(binding);
        if (beforeLaunch != null) {
            if (observed.ready()) return true;
            beforeLaunch.run();
        }
        return launch(binding);
    }

    private boolean launch(TrustedPlugin binding) {
        try {
            supervisor.start(binding.pin());
            if (ready(binding.pin())) {
                owner = binding;
                if (!last.ready() || last.stopped() || last.error() != null) update(true, false, null);
                return true;
            }
        } catch (RuntimeException unavailable) {
            // The process command, paths and provider exception must never leave the supervisor.
        }
        update(false, last.stopped(), "WORKER_NOT_READY");
        return false;
    }

    void abort(TrustedPlugin binding) {
        requireOwner(binding);
        try {
            supervisor.stop(binding.pin());
        } finally {
            update(false, last.stopped(), "WORKER_NOT_READY");
        }
    }

    public Snapshot consumeRevision() {
        if (!predictor.isHeldByCurrentThread()) throw new IllegalStateException("Predictor ownership required");
        update(last.ready(), last.stopped(), last.error());
        return last;
    }

    private void update(boolean ready, boolean stopped, String error) {
        long generation = last.generation() + (ready && !last.ready() ? 1 : 0);
        last = new Snapshot(generation, newRevision(), ready, stopped, false, error);
    }

    private static String newRevision() {
        return UUID.randomUUID().toString();
    }
}
