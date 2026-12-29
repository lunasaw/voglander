package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
class LocalPythonRuntimeSupervisorTest {
    private static final PluginPin PIN = pin("py311-cpu");
    private static final String UNAVAILABLE = "Python worker unavailable";
    private static final String LIMITED = "Python worker restart rate exceeded";
    private final VisionPythonRuntimeProperties properties = new VisionPythonRuntimeProperties();
    private final TestClock clock = new TestClock();
    private Path directory;
    private Path socket;
    private LocalPythonRuntimeSupervisor supervisor;

    @BeforeEach
    void setUp() throws Exception {
        // The default macOS temp path can exceed the Unix domain socket address limit.
        directory = Files.createTempDirectory(Path.of("/tmp"), "vps-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        socket = directory.resolve("worker.sock");
        properties.setSocket(socket.toString());
        properties.setMaxRestartsPerMinute(1);
        properties.setWorkerStartTimeout(Duration.ofSeconds(4));
        command("serve");
        supervisor = new LocalPythonRuntimeSupervisor(properties, clock);
    }

    @AfterEach
    void tearDown() throws IOException {
        supervisor.close();
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) Files.delete(file);
        }
        Files.delete(directory);
    }

    @Test
    void reusesReadyChildAndChargesOnlyRestartsAfterSocketLoss() throws Exception {
        supervisor.start(PIN);
        ProcessHandle first = child();
        supervisor.start(pin("py311-cpu"));
        assertEquals(first, child());
        Files.delete(socket);
        assertTrue(first.isAlive());
        assertFalse(supervisor.isReady(PIN));
        supervisor.start(PIN);
        assertTrue(supervisor.isReady(PIN));
        ProcessHandle second = child();
        assertNotEquals(first, second);
        assertFalse(first.isAlive());
        supervisor.start(PIN);
        assertEquals(second, child());

        Files.delete(socket);
        clock.now = Instant.EPOCH.plusSeconds(60).minusNanos(1);
        assertFailure(LIMITED);
        assertEquals(2, launches().size());
        clock.now = Instant.EPOCH.plusSeconds(60);
        supervisor.start(PIN);
        assertTrue(supervisor.isReady(PIN));
        assertFalse(second.isAlive());
        assertEquals(3, launches().size());
    }

    @Test
    void recoversAfterChildExitWithItsSocketLeftBehind() throws Exception {
        supervisor.start(PIN);
        ProcessHandle first = child();
        Files.createFile(directory.resolve("exit"));
        first.onExit().get(3, TimeUnit.SECONDS);
        assertTrue(Files.exists(socket));
        assertFalse(supervisor.isReady(PIN));
        Files.delete(directory.resolve("exit"));
        supervisor.start(PIN);
        assertTrue(supervisor.isReady(PIN));
        assertNotEquals(first, child());
        assertEquals(2, launches().size());
    }

    @Test
    void refusesReplacedSocketUntilItsOwnerReleasesThePath() throws Exception {
        supervisor.start(PIN);
        ProcessHandle first = child();
        Files.delete(socket);
        try (var other = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            Child.bind(other, socket);
            Object replacement = fileKey();
            assertFalse(supervisor.isReady(PIN));
            assertFailure(UNAVAILABLE);
            assertFalse(first.isAlive());
            assertEquals(replacement, fileKey());
            assertEquals(1, launches().size());
        }
        Files.delete(socket);
        assertFailure(LIMITED);
        clock.now = Instant.EPOCH.plusSeconds(60);
        supervisor.start(PIN);
        assertTrue(supervisor.isReady(PIN));
        assertEquals(2, launches().size());
    }

    @Test
    void neverAdoptsAnOldSocketEvenIfTheNewChildDoesNotBind() throws Exception {
        try (var old = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            Child.bind(old, socket);
        }
        Object previous = fileKey();
        command("idle");
        assertFailure(UNAVAILABLE);
        supervisor.close();
        assertEquals(previous, fileKey());
        assertFalse(Files.exists(directory.resolve("starts")));
    }

    @Test
    void protectsFilesAndLinksWhenStartingOrClosing() throws Exception {
        Files.writeString(socket, "keep");
        assertFailure(UNAVAILABLE);
        assertEquals("keep", Files.readString(socket));
        Files.delete(socket);
        Path target = Files.writeString(directory.resolve("target"), "other");
        Files.createSymbolicLink(socket, target);
        assertFailure(UNAVAILABLE);
        assertEquals(target, Files.readSymbolicLink(socket));
        assertFalse(Files.exists(directory.resolve("starts")));

        Files.delete(socket);
        clock.now = Instant.EPOCH.plusSeconds(60);
        supervisor.start(PIN);
        Files.delete(socket);
        Files.writeString(socket, "replacement");
        assertFalse(supervisor.isReady(PIN));
        supervisor.close();
        assertEquals("replacement", Files.readString(socket));
        assertEquals("other", Files.readString(target));
    }

    @Test
    void rejectsARegularFileCreatedByTheChild() throws Exception {
        command("file");
        assertFailure(UNAVAILABLE);
        assertEquals("keep", Files.readString(socket));
        assertExited();
    }

    @Test
    void failedChildProcessesConsumeRestartsWithoutResettingOnStop() throws Exception {
        command("fail");
        assertFailure(UNAVAILABLE);
        supervisor.stop(PIN);
        assertFailure(UNAVAILABLE);
        assertFailure(LIMITED);
        assertEquals(2, launches().size());
        command("serve");
        clock.now = Instant.EPOCH.plusSeconds(60);
        supervisor.start(PIN);
        assertTrue(supervisor.isReady(PIN));
        assertEquals(3, launches().size());
    }

    @Test
    void stopAndInterruptedCloseReapOnlyTheMatchingWorker() throws Exception {
        supervisor.start(PIN);
        ProcessHandle first = child();
        supervisor.stop(pin("py311-mps-yolo-pose"));
        assertTrue(supervisor.isReady(PIN));
        supervisor.stop(PIN);
        assertFalse(first.isAlive());
        assertTrue(Files.notExists(socket));
        supervisor.start(PIN);
        ProcessHandle second = child();
        Thread.currentThread().interrupt();
        try {
            supervisor.close();
        } finally {
            assertTrue(Thread.interrupted());
        }
        assertFalse(second.isAlive());
        assertFalse(supervisor.isReady(PIN));
        assertTrue(Files.notExists(socket));
        supervisor.close();
    }

    @Test
    void interruptDuringStartupTerminatesTheChildAndPreservesTheInterrupt() throws Exception {
        command("idle");
        properties.setWorkerStartTimeout(Duration.ofSeconds(30));
        var task = new FutureTask<>(() -> {
            var error = assertThrows(IllegalStateException.class, () -> supervisor.start(PIN));
            assertEquals(UNAVAILABLE, error.getMessage());
            return Thread.currentThread().isInterrupted();
        });
        Thread starter = new Thread(task);
        starter.start();
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!Files.exists(directory.resolve("idle")) && System.nanoTime() < until) Thread.sleep(10);
            assertTrue(Files.exists(directory.resolve("idle")));
            starter.interrupt();
            assertTrue(task.get(3, TimeUnit.SECONDS));
            assertExited();
            assertFalse(supervisor.isReady(PIN));
        } finally {
            starter.interrupt();
            starter.join(3000);
        }
    }

    @Test
    void launchesProductionScriptWithThePinnedMpsArgumentsAndCleansUp() throws Exception {
        PluginPin mps = configureMps();
        properties.setWorkerCommand(List.of());
        Path python = Path.of(System.getProperty("vision.test.python", "/usr/bin/python3")).toRealPath();
        properties.setPythonExecutable(python.toString());
        properties.setWorkerScript(Path.of("..", "plugins", "vision-runtime", "realtime_worker.py").toRealPath().toString());
        // The production script imports the inference libraries lazily. No model or frame is used.
        supervisor.start(mps);
        assertTrue(supervisor.isReady(mps));
        Object identity = fileKey();
        supervisor.start(mps);
        assertEquals(identity, fileKey());
        supervisor.close();
        assertTrue(Files.notExists(socket));
    }

    private PluginPin configureMps() {
        PluginPin mps = pin("py311-mps-yolo-pose");
        properties.setProfile(mps.profile());
        properties.setAccelerator("mps");
        properties.setModelPath(directory.resolve("model.pt").toString());
        return mps;
    }

    @Test
    void mpsWorkerReceivesExplicitlyDisabledCpuFallback() throws Exception {
        PluginPin mps = configureMps();
        supervisor.start(mps);
        assertTrue(supervisor.isReady(mps));
        assertEquals(child().pid() + " 0", launches().get(0));
    }

    private static PluginPin pin(String profile) {
        return new PluginPin("lunasaw.yolo-person", "yolo-person-default", "1.0.0", "1".repeat(64),
            profile, "person", "2".repeat(64));
    }

    private void command(String mode) throws Exception {
        Path classes = Path.of(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        properties.setWorkerCommand(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toRealPath().toString(),
            "-cp", classes.toString(), Child.class.getName(), socket.toString(), mode));
    }

    private void assertFailure(String message) {
        assertEquals(message, assertThrows(IllegalStateException.class, () -> supervisor.start(PIN)).getMessage());
        assertFalse(supervisor.isReady(PIN));
    }

    private Object fileKey() throws IOException {
        return Files.readAttributes(socket, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    private List<String> launches() throws IOException {
        return Files.readAllLines(directory.resolve("starts"));
    }

    private long lastPid() throws IOException {
        var records = launches();
        return Long.parseLong(records.get(records.size() - 1).split(" ")[0]);
    }

    private ProcessHandle child() throws IOException {
        return ProcessHandle.of(lastPid()).orElseThrow();
    }

    private void assertExited() throws IOException {
        assertFalse(ProcessHandle.of(lastPid()).map(ProcessHandle::isAlive).orElse(false));
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.EPOCH;
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }

    /** A JDK-only child. Leave the socket on disk to model an ungraceful worker exit. */
    public static final class Child {
        private static void bind(ServerSocketChannel server, Path path) throws IOException {
            server.bind(UnixDomainSocketAddress.of(path));
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }

        public static void main(String[] args) throws Exception {
            Path socket = Path.of(args[0]);
            Files.writeString(socket.resolveSibling("starts"),
                ProcessHandle.current().pid() + " " + System.getenv("PYTORCH_ENABLE_MPS_FALLBACK") + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                switch (args[1]) {
                    case "fail" -> { return; }
                    case "idle" -> Files.createFile(socket.resolveSibling("idle"));
                    case "file" -> Files.writeString(socket, "keep");
                    case "serve" -> bind(server, socket);
                    default -> throw new IllegalArgumentException();
                }
                while (!Files.exists(socket.resolveSibling("exit"))) Thread.sleep(20);
            }
        }
    }
}
