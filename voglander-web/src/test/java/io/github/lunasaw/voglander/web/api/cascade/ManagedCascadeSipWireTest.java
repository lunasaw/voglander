package io.github.lunasaw.voglander.web.api.cascade;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedCascadeSipWireTest {
    @TempDir Path temp;

    @Test
    void publishedSipProxyTransmitsPreparedCallIdAndExactCascadeIdentity() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path log = temp.resolve("wire.log");
        Process child = new ProcessBuilder(java, "-cp", classPath, ManagedCascadeSipWireFixture.class.getName())
            .directory(temp.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            if (!child.waitFor(15, TimeUnit.SECONDS)) {
                throw new AssertionError("Managed SIP wire probe timed out: " + Files.readString(log));
            }
            String transcript = Files.readString(log);
            assertEquals(0, child.exitValue(), transcript);
            assertTrue(transcript.contains("REAL_SIP_INVITE_PASS"), transcript);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(3, TimeUnit.SECONDS);
            }
        }
    }
}
