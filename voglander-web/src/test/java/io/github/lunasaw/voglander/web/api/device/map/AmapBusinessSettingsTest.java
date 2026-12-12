package io.github.lunasaw.voglander.web.api.device.map;

import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class AmapBusinessSettingsTest {
    @TempDir Path dir;
    static final String WEB = "fixture_browser";
    static final String CODE = "c".repeat(32);

    static AmapBusinessSettings settings(Path dir, String material) {
        return new AmapBusinessSettings("", CODE, dir.resolve("map").toString(), material.repeat(32));
    }

    @ParameterizedTest
    @ValueSource(strings = {"rotated", "invalid", "malformed", "missing", "structure", "long", "lines"})
    void refusalPreservesOriginal(String kind) throws Exception {
        Path file = dir.resolve("map");
        var old = settings(dir, "A");
        old.save(WEB, CODE);
        var next = settings(dir, switch (kind) {
            case "rotated" -> "B";
            case "missing" -> "";
            default -> "A";
        });
        boolean structural = false;
        switch (kind) {
            case "invalid" -> {
                String sealed = org.springframework.test.util.ReflectionTestUtils.invokeMethod(old, "crypt", "bad", true, false);
                Files.writeString(file, WEB + "\n" + sealed);
            }
            case "malformed" -> Files.writeString(file, WEB + "\n!");
            case "structure", "lines", "long" -> {
                structural = true;
                Files.writeString(file, kind.equals("lines") ? WEB : kind.equals("long") ? WEB + "\n" + "x".repeat(512) : "!\n!");
            }
        }
        String replacement = structural ? CODE : "";
        Files.setLastModifiedTime(file, FileTime.fromMillis(1000000000));
        var stamp = Files.getLastModifiedTime(file);
        var bytes = Files.readAllBytes(file);
        try (var files = Files.list(dir)) {
            int expected = structural ? 503 : 409;
            assertAll(
                () -> assertEquals(expected, assertThrows(ResponseStatusException.class,
                    () -> next.save("fixture_changed", replacement)).getStatusCode().value()),
                () -> assertTrue(java.util.Arrays.equals(bytes, Files.readAllBytes(file))),
                () -> assertEquals(stamp, Files.getLastModifiedTime(file)),
                () -> assertEquals(1, files.count()));
        }
    }

    @Test void recoveryAndRetention() throws Exception {
        var old = settings(dir, "A");
        old.save(WEB, CODE);
        var next = settings(dir, "B");
        assertFalse(next.browserCredentialsConfigured());
        assertTrue(next.current().securityCode().isEmpty());
        next.save(WEB, "b".repeat(32));
        String sealed = Files.readAllLines(dir.resolve("map")).get(1);
        next.save("fixture_changed", "");
        assertTrue(next.current().ready());
        assertTrue(sealed.equals(Files.readAllLines(dir.resolve("map")).get(1)));
    }
}
