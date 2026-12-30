package io.github.lunasaw.voglander.service.live;

import static io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Definition.EMBEDDED_ZLM_ENABLED;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.github.lunasaw.voglander.intergration.wrapper.zlm.embedded.EmbeddedZlmProcess;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.embedded.EmbeddedZlmProcess.Child;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager;
import io.github.lunasaw.voglander.manager.manager.RuntimeSettingsManager.Value;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Owns only the local child. Its regular ZLM hooks drive the existing node lifecycle. */
@Service
@Slf4j
@RequiredArgsConstructor
public class EmbeddedZlmService {
    private final RuntimeSettingsManager settings;
    private final EmbeddedZlmProcess process;
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "embedded-zlm");
        thread.setDaemon(true);
        return thread;
    });
    private String callback;
    private Child child;
    private String state = "STOPPED";
    private String reason;

    public record Status(boolean enabled, long version, String platform, boolean supported, String state, String reason) {}

    public static class Conflict extends RuntimeException {
        Conflict(String cause) {
            super(cause);
        }
    }

    private Value setting() {
        return settings.read(EMBEDDED_ZLM_ENABLED)
            .orElseGet(() -> new Value(process.enabledByDefault(), 0, null));
    }

    public synchronized Status read() {
        return status(setting());
    }

    private Status status(Value value) {
        return new Status(value.enabled(), value.version(), process.platform(), process.supported(), state,
            reason == null ? process.packageIssue() : reason);
    }

    public synchronized void restore(String callback) {
        this.callback = callback;
        try {
            if (setting().enabled() && "STOPPED".equals(state)) {
                String issue = process.preflight();
                if (issue == null) start();
                else failed(issue);
            }
        } catch (RuntimeException e) {
            log.warn("无法恢复内置 ZLM 设置");
            failed("START_FAILED");
        }
    }

    public synchronized Status save(boolean enabled, long expectedVersion) {
        Value value = setting();
        if (expectedVersion != value.version()) throw new Conflict("VERSION");
        if (enabled == value.enabled() && !"FAILED".equals(state)) return status(value);
        if (enabled) {
            if (callback == null || child != null || "STOPPING".equals(state)) throw new Conflict("INSTANCE_BUSY");
            String issue = process.preflight();
            if (issue != null) throw new Conflict(issue);
        }
        if (value.enabled() != enabled) {
            value = settings.compareAndSet(EMBEDDED_ZLM_ENABLED, enabled, expectedVersion)
                .orElseThrow(() -> new Conflict("VERSION"));
        }
        if (enabled) {
            start();
        } else {
            state = "STOPPING";
            reason = null;
            worker.execute(() -> stop(null));
        }
        return status(value);
    }

    private void start() {
        state = "STARTING";
        reason = null;
        worker.execute(this::launch);
    }

    private void launch() {
        try {
            synchronized (this) {
                if (!"STARTING".equals(state)) return;
            }
            var running = process.launch(callback);
            synchronized (this) {
                child = running;
                if (!"STARTING".equals(state)) return;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (running.alive() && System.nanoTime() < deadline) {
                boolean ready = running.healthy();
                synchronized (this) {
                    if (!"STARTING".equals(state)) return;
                    if (ready && running.alive()) {
                        state = "RUNNING";
                        running.onExit(() -> exited(running));
                        return;
                    }
                }
                Thread.sleep(200);
            }
            stop(running.alive() ? "START_TIMEOUT" : "PROCESS_EXITED");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stop("START_FAILED");
        } catch (IOException | RuntimeException e) {
            stop("START_FAILED");
        }
    }

    private synchronized void exited(Child running) {
        if (child == running && "RUNNING".equals(state)) worker.execute(() -> stop("PROCESS_EXITED"));
    }

    private void stop(String failure) {
        Child current;
        synchronized (this) {
            current = child;
        }
        boolean stopped = current == null || current.stop();
        synchronized (this) {
            if (stopped) child = null;
            if (failure != null && "STOPPING".equals(state)) return;
            if (!stopped) failed("STOP_FAILED");
            else if (failure != null) failed(failure);
            else {
                state = "STOPPED";
                reason = null;
            }
        }
    }

    private void failed(String issue) {
        state = "FAILED";
        reason = issue;
        log.warn("内置 ZLM 运行失败，原因 {}", issue);
    }

    @PreDestroy
    public void shutdown() {
        synchronized (this) {
            if (worker.isShutdown()) return;
            state = "STOPPING";
            worker.execute(() -> stop(null));
            worker.shutdown();
        }
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) log.warn("内置 ZLM 尚未确认退出");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
