package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Owns one long-lived same-host worker process. Process arguments are platform configuration, never job input. */
@Service
@ConditionalOnProperty(prefix = "voglander.vision-runtime", name = "enabled", havingValue = "true")
public final class LocalPythonRuntimeSupervisor implements PythonRuntimeSupervisor {
    private final VisionPythonRuntimeProperties properties;
    private final Object lock = new Object();
    private final Clock clock;
    private final PythonWorkerRestartBudget restartBudget;
    private Process process;
    private PythonWorkerTransport.PluginPin activePlugin;

    public LocalPythonRuntimeSupervisor(VisionPythonRuntimeProperties properties) {
        this(properties, Clock.systemUTC());
    }

    LocalPythonRuntimeSupervisor(VisionPythonRuntimeProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.restartBudget = new PythonWorkerRestartBudget(properties.getMaxRestartsPerMinute());
    }

    @Override
    public void start(PythonWorkerTransport.PluginPin plugin) {
        Objects.requireNonNull(plugin);
        synchronized (lock) {
            if (process != null && process.isAlive() && samePlugin(activePlugin, plugin)) return;
            boolean restart = process != null || activePlugin != null;
            PythonWorkerTransport.PluginPin restartOwner = activePlugin == null ? plugin : activePlugin;
            if (restart && !restartBudget.tryAcquire(restartKey(restartOwner), clock.instant())) {
                throw new IllegalStateException("Python worker restart rate exceeded");
            }
            if (process != null) stop(plugin);
            if (!"uds".equals(properties.getTransport()) || properties.getSocket().isBlank()
                || properties.getWorkerCommand().isEmpty() && properties.getWorkerScript().isBlank()) {
                throw new IllegalStateException("Python worker is not configured");
            }
            if (!properties.getProfile().equals(plugin.profile())) {
                throw new IllegalStateException("Python worker profile does not match trusted plugin");
            }
            if ("mps".equals(properties.getAccelerator()) && properties.getModelPath().isBlank()) {
                throw new IllegalStateException("MPS worker model path is not configured");
            }
            try {
                process = new ProcessBuilder(command(plugin)).redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                waitForSocket(process, Path.of(properties.getSocket()), properties.getWorkerStartTimeout());
                activePlugin = plugin;
            } catch (IOException | RuntimeException error) {
                if (process != null) process.destroyForcibly();
                process = null;
                activePlugin = null;
                throw new IllegalStateException("Python worker unavailable", error);
            }
        }
    }

    @Override
    public boolean isReady(PythonWorkerTransport.PluginPin plugin) {
        synchronized (lock) {
            return process != null && process.isAlive() && socketReady(Path.of(properties.getSocket()));
        }
    }

    @Override
    public void stop(PythonWorkerTransport.PluginPin plugin) {
        synchronized (lock) {
            if (process != null) {
                process.destroy();
                try { if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); process.destroyForcibly(); }
                process = null;
                activePlugin = null;
            }
        }
    }

    @Override public void close() { stop(null); }

    private List<String> command(PythonWorkerTransport.PluginPin plugin) {
        List<String> configured = properties.getWorkerCommand();
        if (!configured.isEmpty()) return safeCommand(configured);
        Path executable = safeExecutable(properties.getPythonExecutable());
        Path script = safeExecutable(properties.getWorkerScript());
        List<String> command = new ArrayList<>(List.of(executable.toString(), "-I", "-B", script.toString(),
            "--socket", properties.getSocket(), "--expected-bundle-sha256", plugin.bundleSha256(),
            "--expected-model-asset-id", plugin.modelAssetId(), "--expected-model-asset-sha256", plugin.modelAssetSha256(),
            "--profile", plugin.profile(), "--accelerator", properties.getAccelerator()));
        if (!properties.getModelPath().isBlank()) {
            command.add("--model-path");
            command.add(properties.getModelPath());
        }
        return List.copyOf(command);
    }
    private static List<String> safeCommand(List<String> command) {
        if (command.size() < 2 || command.size() > 12 || command.stream().anyMatch(v -> v == null || v.isBlank() || v.length() > 512))
            throw new IllegalArgumentException("Invalid worker command");
        safeExecutable(command.get(0));
        return List.copyOf(command);
    }
    private static Path safeExecutable(String value) {
        Path path = Path.of(value);
        try {
            if (!path.isAbsolute() || !path.normalize().equals(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.isReadable(path)) throw new IllegalArgumentException("Invalid worker executable");
        } catch (RuntimeException error) { throw new IllegalArgumentException("Invalid worker executable", error); }
        return path;
    }
    private static void waitForSocket(Process process, Path socket, Duration timeout) {
        long end = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < end && process.isAlive()) {
            if (socketReady(socket)) return;
            try { Thread.sleep(25); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("Worker startup interrupted"); }
        }
        throw new IllegalStateException("Worker startup timeout");
    }
    private static boolean socketReady(Path socket) {
        try { return socket.isAbsolute() && Files.exists(socket, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(socket); }
        catch (RuntimeException error) { return false; }
    }
    private static boolean samePlugin(PythonWorkerTransport.PluginPin left, PythonWorkerTransport.PluginPin right) {
        return left != null && right != null && left.pluginId().equals(right.pluginId())
            && left.pluginInstanceId().equals(right.pluginInstanceId()) && left.version().equals(right.version())
            && left.bundleSha256().equals(right.bundleSha256()) && left.profile().equals(right.profile())
            && left.modelAssetId().equals(right.modelAssetId()) && left.modelAssetSha256().equals(right.modelAssetSha256());
    }

    private static String restartKey(PythonWorkerTransport.PluginPin plugin) {
        return plugin.pluginId() + "|" + plugin.pluginInstanceId() + "|" + plugin.version()
            + "|" + plugin.bundleSha256() + "|" + plugin.profile();
    }
}
