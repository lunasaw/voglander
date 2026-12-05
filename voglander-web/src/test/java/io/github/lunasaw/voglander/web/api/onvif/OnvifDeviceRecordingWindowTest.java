package io.github.lunasaw.voglander.web.api.onvif;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class OnvifDeviceRecordingWindowTest {
    private final Instant start = Instant.parse("2026-01-01T00:00:00Z");

    @Test void checksWindowBeforeCallingCamera() {
        assertDoesNotThrow(() -> OnvifDeviceRecording.validateWindow(start, start.plus(31, ChronoUnit.DAYS)));
        for (Instant invalid : new Instant[]{null, start.minusSeconds(1), start, start.plus(31, ChronoUnit.DAYS).plusSeconds(1)}) {
            var failure = assertThrows(ResponseStatusException.class,
                () -> OnvifDeviceRecording.validateWindow(start, invalid));
            assertEquals(HttpStatus.BAD_REQUEST, failure.getStatusCode());
        }
    }
}
