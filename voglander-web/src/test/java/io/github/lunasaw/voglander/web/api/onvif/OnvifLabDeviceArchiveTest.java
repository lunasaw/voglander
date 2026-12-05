package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class OnvifLabDeviceArchiveTest {
    private final OnvifLab lab = mock(OnvifLab.class);
    private final OnvifDeviceRecording recording = mock(OnvifDeviceRecording.class);
    private final OnvifMedia media = mock(OnvifMedia.class);
    private final OnvifLabDeviceArchive archive = new OnvifLabDeviceArchive(lab, recording, media, "", "zlm-lab", "", 18554, 11935);

    @Test
    void callerWithoutOwnedLabCannotOperateTheFixture() {
        when(lab.ownedFixtureSession("other")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        assertEquals(HttpStatus.NOT_FOUND,
            assertThrows(ResponseStatusException.class, () -> archive.capabilities("other")).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND,
            assertThrows(ResponseStatusException.class, () -> archive.state("other",
                new OnvifDeviceRecording.JobQuery(null, "job"))).getStatusCode());
        verifyNoInteractions(recording, media);
    }

    @Test
    void noReplayOrSoapOperationWithoutInitializedArchive() {
        when(lab.ownedFixtureSession("owner")).thenReturn("lab-owned");
        assertEquals(HttpStatus.CONFLICT,
            assertThrows(ResponseStatusException.class, () -> archive.jobs("owner")).getStatusCode());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
            assertThrows(ResponseStatusException.class, () -> archive.capabilities("owner")).getStatusCode());
        verifyNoInteractions(recording, media);
    }
}
