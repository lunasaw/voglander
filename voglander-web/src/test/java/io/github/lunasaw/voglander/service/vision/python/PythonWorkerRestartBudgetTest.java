package io.github.lunasaw.voglander.service.vision.python;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PythonWorkerRestartBudgetTest {
    @Test
    void repeatedStartupFailureConsumesTheBudgetEvenWithNoLiveChild(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var properties = new VisionPythonRuntimeProperties();
        properties.setMaxRestartsPerMinute(1);
        properties.setSocket(dir.resolve("missing.sock").toString());
        properties.setWorkerCommand(java.util.List.of(dir.resolve("missing-python").toString(), "worker"));
        var pin = new io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin(
            "lunasaw.yolo-person", "yolo-person-default", "1.0.0", "1".repeat(64),
            "py311-cpu", "person", "2".repeat(64));
        var clock = java.time.Clock.fixed(Instant.EPOCH, java.time.ZoneOffset.UTC);
        try (var supervisor = new LocalPythonRuntimeSupervisor(properties, clock)) {
            for (int i = 0; i < 2; i++) {
                var failure = assertThrows(IllegalStateException.class, () -> supervisor.start(pin));
                assertEquals("Python worker unavailable", failure.getMessage());
            }
            assertEquals("Python worker restart rate exceeded",
                assertThrows(IllegalStateException.class, () -> supervisor.start(pin)).getMessage());
            assertFalse(supervisor.isReady(pin));
        }
    }

    @Test
    void rejectsTheNextRestartInsideTheSlidingMinute() {
        var budget = new PythonWorkerRestartBudget(2);
        Instant now = Instant.parse("2026-12-29T08:00:00Z");
        assertTrue(budget.tryAcquire("plugin-a", now));
        assertTrue(budget.tryAcquire("plugin-a", now.plusSeconds(30)));
        assertFalse(budget.tryAcquire("plugin-a", now.plusSeconds(59)));
        assertEquals(2, budget.count("plugin-a", now.plusSeconds(59)));
    }

    @Test
    void expiresEntriesAtTheOneMinuteBoundaryAndKeepsKeysIndependent() {
        var budget = new PythonWorkerRestartBudget(1);
        Instant now = Instant.parse("2026-12-29T08:00:00Z");
        assertTrue(budget.tryAcquire("plugin-a", now));
        assertFalse(budget.tryAcquire("plugin-a", now.plusSeconds(59).plusNanos(999_999_999)));
        assertTrue(budget.tryAcquire("plugin-a", now.plusSeconds(60)));
        assertTrue(budget.tryAcquire("plugin-b", now));
    }

    @Test
    void rejectsInvalidLimitsAndIdentities() {
        assertThrows(IllegalArgumentException.class, () -> new PythonWorkerRestartBudget(0));
        var budget = new PythonWorkerRestartBudget(1);
        assertThrows(IllegalArgumentException.class, () -> budget.tryAcquire("", Instant.now()));
        assertThrows(IllegalArgumentException.class, () -> budget.tryAcquire("plugin-a", null));
    }
}
