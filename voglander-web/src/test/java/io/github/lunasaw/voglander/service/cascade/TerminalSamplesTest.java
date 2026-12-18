package io.github.lunasaw.voglander.service.cascade;

import static org.junit.jupiter.api.Assertions.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TerminalSamplesTest {
    private final UUID id = UUID.randomUUID();
    private final TerminalSamples samples = new TerminalSamples();
    private final long second = TimeUnit.SECONDS.toNanos(1);

    @Test void twoIndependentConsistentSamplesAreRequired() {
        assertFalse(samples.observe(id, "binding-A", 1, 1));
        assertFalse(samples.observe(id, "binding-A", 2, 2));
        assertTrue(samples.observe(id, "binding-A", 2 * second, 2 * second));
        assertFalse(samples.observe(id, "binding-A", 4 * second, 4 * second));
    }

    @Test void unknownOrDifferentGenerationAndRestartDiscardPreviousProof() {
        assertFalse(samples.observe(id, "first", 1, 1));
        samples.invalidate(id);
        assertFalse(samples.observe(id, "first", 2 * second, 2 * second));
        assertFalse(samples.observe(id, "replacement", 4 * second, 4 * second));
        assertFalse(new TerminalSamples().observe(id, "replacement", 6 * second, 6 * second));
        assertFalse(samples.observe(id, "replacement", 90 * second, 90 * second));
        assertFalse(samples.observe(UUID.randomUUID(), "replacement", 92 * second, 92 * second));
    }

    @Test void slowRequestCannotSubstituteForTheGapBetweenObservations() {
        assertFalse(samples.observe(id, "same", 0, second));
        assertFalse(samples.observe(id, "same", second, 3 * second));
        assertFalse(samples.observe(id, "same", 4 * second, 40 * second));
        assertFalse(samples.observe(id, "same", 41 * second, 42 * second));
        assertTrue(samples.observe(id, "same", 44 * second, 45 * second));
    }
}
