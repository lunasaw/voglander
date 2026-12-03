package io.github.lunasaw.voglander.service.vision;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class FixtureBindingsTest {
    @Test void ignoresUnprovisionedAliasesAndKeepsOnlyTheDynamicRegistry() {
        var registry = FixtureBindings.parse("west=34020000001320000004:34020000001310000004,north=34020000001320000001:34020000001310000001");
        var units = registry.allowed(List.of(new FixtureBindings.Source("north", "source-1"),
                new FixtureBindings.Source("unregistered", "source-2"), new FixtureBindings.Source("west", "source-3")),
            (device, channel) -> device.endsWith("1"));
        assertEquals(List.of(new VisionTaskInput.Work("source-1", "34020000001320000001", "34020000001310000001")), units);
    }

    @Test void rejectsDuplicateAndMalformedFixtureBindings() {
        assertThrows(IllegalArgumentException.class, () -> FixtureBindings.parse("cam=https://example.com"));
        assertThrows(IllegalArgumentException.class, () -> FixtureBindings.parse(
            "cam=34020000001320000001:34020000001310000001,another=34020000001320000001:34020000001310000001"));
    }
}
