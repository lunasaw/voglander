package io.github.lunasaw.voglander.service.vision.python;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PythonWorkerRestartBudgetTest {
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
