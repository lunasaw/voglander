package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Owns one long-lived same-host worker process. Process arguments are platform configuration, never job input. */
public final class LocalPythonRuntimeSupervisor implements PythonRuntimeSupervisor {
    // Matches the worker distributed in deploy/single-site/VISION-RUNTIME.md, including installed copies.
    private static final String BUNDLED_WORKER_SHA256 = "c4b9ae5cc3df4c95570b3bf01468c1c07f91082a42681f434f2609acf673539b";
    private final LocalPythonArtifact.ModelCheck cpuModels = new LocalPythonArtifact.ModelCheck();
    private final VisionPythonRuntimeProperties properties;
    private final Object lock = new Object();
    private final Clock clock;
    private final PythonWorkerRestartBudget restartBudget;
    private final java.util.Set<String> attempted = new java.util.HashSet<>();
    private Process process;
    private PythonWorkerTransport.PluginPin activePlugin;
    private WorkerSocket activeSocket;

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
            if (isReady(plugin)) return;
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Worker startup interrupted");
            requireConfiguration(plugin);
            // Only the first launch is free. A failed launch clears the process
            // handle but must not turn every subsequent attempt into a cold start.
            String key = restartKey(plugin);
            if (!attempted.add(key) && !restartBudget.tryAcquire(key, clock.instant())) {
                throw new IllegalStateException("Python worker restart rate exceeded");
            }
            stop(null);
            try {
                Path socket = Path.of(properties.getSocket());
                verifyDirectory(socket);
                // A pre-existing path cannot prove this child bound anything. Do not let a
                // configured command unlink it either, even if it looks like an old UDS.
                if (!Files.notExists(socket, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Worker path occupied");
                ProcessBuilder builder = new ProcessBuilder(command(plugin)).redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
                if ("mps".equals(properties.getAccelerator())) {
                    builder.environment().put("PYTORCH_ENABLE_MPS_FALLBACK", "0");
                }
                process = builder.start();
                activeSocket = waitForSocket(process, socket, properties.getWorkerStartTimeout());
                activePlugin = plugin;
            } catch (IOException | RuntimeException error) {
                stop(null);
                throw new IllegalStateException("Python worker unavailable", error);
            }
        }
    }

    private void requireConfiguration(PythonWorkerTransport.PluginPin plugin) {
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
    }

    /** Only the flow designer requires real detection. Legacy CPU protocol fixtures still use start directly. */
    boolean supportsDetection(PythonWorkerTransport.PluginPin pin) {
        try {
            requireConfiguration(pin);
            verifyDirectory(Path.of(properties.getSocket()));
            // Use the same generated or explicit arguments and path checks as a launch, without charging its budget.
            var args = command(pin);
            if (!Files.isExecutable(Path.of(args.get(0))) || args.contains("--fixture")
                || args.stream().anyMatch(arg -> arg.indexOf('\0') >= 0)) return false;
            // The MPS catalog already checks the manifest, worker and model against this pin.
            if (!"py311-cpu".equals(pin.profile())) return true;
            Path script = entryScript(args);
            if (script == null) return true;
            var worker = LocalPythonArtifact.inspect(script.toString(), "");
            if (!worker.digestMatches(BUNDLED_WORKER_SHA256)) {
                // Replacing a pinned copy must not silently reclassify it as a custom implementation.
                return !BUNDLED_WORKER_SHA256.equals(pin.bundleSha256()) && worker.unchanged();
            }
            return properties.getSocket().equals(option(args, "--socket"))
                && pin.bundleSha256().equals(option(args, "--expected-bundle-sha256"))
                && pin.modelAssetId().equals(option(args, "--expected-model-asset-id"))
                && pin.modelAssetSha256().equals(option(args, "--expected-model-asset-sha256"))
                && cpuModels.matches(LocalPythonArtifact.inspect(option(args, "--model-path"), ""),
                    pin.modelAssetSha256(), worker);
        } catch (IOException | NoSuchAlgorithmException | IllegalStateException | IllegalArgumentException
                 | SecurityException | UnsupportedOperationException invalid) {
            return false;
        }
    }

    /** An argument to a custom program is not necessarily a worker script. */
    private Path entryScript(List<String> args) {
        if (properties.getWorkerCommand().isEmpty()) return Path.of(properties.getWorkerScript());
        Path program = Path.of(args.get(0));
        if (args.get(0).endsWith(".py")) return program;
        if (!args.get(0).equals(properties.getPythonExecutable())
            && !program.getFileName().toString().matches("python(?:[0-9]+(?:[.][0-9]+)?)?")) return null;
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if ("-m".equals(arg) || "-c".equals(arg)) return null;
            if ("-W".equals(arg) || "-X".equals(arg) || "--check-hash-based-pycs".equals(arg)) {
                i++;
                continue;
            }
            if (arg.startsWith("-")) continue;
            return safeExecutable(arg);
        }
        return null;
    }

    private static String option(List<String> command, String name) {
        for (int i = command.size() - 1; i >= 0; i--) {
            String arg = command.get(i);
            if (arg.startsWith(name + "=")) return arg.substring(name.length() + 1);
            if (arg.equals(name)) return i + 1 < command.size() ? command.get(i + 1) : "";
        }
        return "";
    }

    boolean matchesOrIdle(PythonWorkerTransport.PluginPin plugin) {
        synchronized (lock) {
            return process == null || plugin.equals(activePlugin);
        }
    }

    @Override
    public boolean isReady(PythonWorkerTransport.PluginPin plugin) {
        synchronized (lock) {
            return process != null && process.isAlive() && activePlugin != null && activePlugin.equals(plugin)
                && activeSocket.path().equals(Path.of(properties.getSocket())) && activeSocket.isCurrent();
        }
    }

    @Override
    public void stop(PythonWorkerTransport.PluginPin plugin) {
        synchronized (lock) {
            if (process == null || plugin != null && !plugin.equals(activePlugin)) return;
            process.destroy();
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
            // destroyForcibly is asynchronous. Do not release the path while the old child
            // can still bind it. A bounded join also preserves an interrupted caller's flag.
            if (process.isAlive()) process.onExit().orTimeout(2, TimeUnit.SECONDS).join();
            process = null;
            activePlugin = null;
            WorkerSocket previous = activeSocket;
            activeSocket = null;
            if (previous != null && previous.isCurrent()) {
                try {
                    Files.deleteIfExists(previous.path());
                } catch (IOException error) {
                    throw new IllegalStateException("Worker socket cleanup failed", error);
                }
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

    private static WorkerSocket waitForSocket(Process process, Path socket, Duration timeout) throws IOException {
        long end = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < end && process.isAlive()) {
            try {
                WorkerSocket bound = WorkerSocket.read(socket);
                if (bound != null && process.isAlive()) return bound;
            } catch (NoSuchFileException pending) {
                // The worker has not bound its socket yet.
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Worker startup interrupted", interrupted);
            }
        }
        throw new IllegalStateException("Worker startup timeout");
    }

    private static void verifyDirectory(Path socket) throws IOException {
        if (!socket.isAbsolute() || !socket.normalize().equals(socket) || socket.getParent() == null) {
            throw new IOException("Invalid worker socket path");
        }
        var directory = Files.readAttributes(socket.getParent(), PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!directory.isDirectory() || !directory.owner().getName().equals(System.getProperty("user.name"))
            || !directory.permissions().equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("Unsafe worker socket directory");
        }
    }

    /** The worker protocol has no health probe. An empty connection would be a malformed job. */
    private record WorkerSocket(Path path, Object fileKey, FileTime created) {
        static WorkerSocket read(Path path) throws IOException {
            verifyDirectory(path);
            var attributes = Files.readAttributes(path, "unix:mode,owner,fileKey,creationTime", LinkOption.NOFOLLOW_LINKS);
            int mode = (int) attributes.get("mode");
            if ((mode & 0170000) != 0140000 || attributes.get("fileKey") == null
                || !((UserPrincipal) attributes.get("owner")).getName().equals(System.getProperty("user.name"))) {
                throw new IOException("Invalid worker socket");
            }
            // bind and chmod are separate operations in the worker.
            if ((mode & 0777) != 0600) return null;
            return new WorkerSocket(path, attributes.get("fileKey"), (FileTime) attributes.get("creationTime"));
        }

        boolean isCurrent() {
            try {
                return equals(read(path));
            } catch (IOException | RuntimeException unavailable) {
                return false;
            }
        }
    }

    private static String restartKey(PythonWorkerTransport.PluginPin plugin) {
        return plugin.pluginId() + "|" + plugin.pluginInstanceId() + "|" + plugin.version()
            + "|" + plugin.bundleSha256() + "|" + plugin.profile();
    }
}
