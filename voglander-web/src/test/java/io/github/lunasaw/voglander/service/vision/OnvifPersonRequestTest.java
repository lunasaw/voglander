package io.github.lunasaw.voglander.service.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.common.exception.ServiceException;

class OnvifPersonRequestTest {
    private static final String DEVICE = "68904cb2-a506-4207-ab87-c087120cbde2";
    private static final Instant NOW = Instant.parse("2026-12-05T09:20:01Z");

    @Test void persistsOnlyAnEnrolledDeviceIdentifierAndGenericDetector() {
        var command = create(DEVICE, VisionTaskTemplate.SINGLE_LIVE, "PERSON", null, null);
        var plan = VisionTaskHandler.parse(command.payload());
        assertEquals(DEVICE, plan.onvifDeviceId());
        assertEquals(VisionTaskTemplate.Detector.PERSON, plan.detector());
        assertFalse(command.payload().containsKey("subject"));
        assertFalse(command.payload().containsKey("channelIds"));
    }

    @Test void rejectsUrlsAndModesOtherThanGenericLiveDetection() {
        assertThrows(ServiceException.class,
            () -> create("rtsp://example.org/stream", VisionTaskTemplate.SINGLE_LIVE, "PERSON", null, null));
        assertThrows(ServiceException.class,
            () -> create(DEVICE, VisionTaskTemplate.ARCHIVE, "PERSON", null, null));
        assertThrows(ServiceException.class,
            () -> create(DEVICE, VisionTaskTemplate.SINGLE_LIVE, "SYNTHETIC_FACE", "amber", null));
        assertThrows(ServiceException.class,
            () -> create(DEVICE, VisionTaskTemplate.SINGLE_LIVE, "PERSON", "amber", null));
        assertThrows(ServiceException.class,
            () -> create(DEVICE, VisionTaskTemplate.SINGLE_LIVE, "PERSON", null, List.of("34020000001310000081")));
    }

    private static io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand create(
        String id, VisionTaskTemplate template, String detector, String subject, List<String> channels) {
        return VisionTaskCommands.create(
            new VisionTaskCommands.Request(template, detector, subject, null, null, null, null, null, channels, id),
            "1", "onvif-person-test", NOW, ZoneOffset.UTC);
    }
}
