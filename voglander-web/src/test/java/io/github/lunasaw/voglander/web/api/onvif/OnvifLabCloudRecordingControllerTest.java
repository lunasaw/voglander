package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class OnvifLabCloudRecordingControllerTest {
    private static final String ROOT = "/api/v1/onvif/lab/cloud-recording";

    @Test
    void streamIdentityIsolatedPerSimulatorSessionOwnerAndLane() {
        var main = OnvifLabCloudRecorder.stream("alice", "run-1", false);
        assertTrue(main.matches("onvif_lab_[a-f0-9]{32}"));
        assertEquals(main, OnvifLabCloudRecorder.stream("alice", "run-1", false));
        assertNotEquals(main, OnvifLabCloudRecorder.stream("alice", "run-1", true));
        assertNotEquals(main, OnvifLabCloudRecorder.stream("alice", "run-2", false));
        assertNotEquals(main, OnvifLabCloudRecorder.stream("bob", "run-1", false));
    }

    @SuppressWarnings("unchecked")
    @Test
    void rejectsForeignSessionEvenForGrantAndUsesOnlyOwnerBoundSoapSource() throws Exception {
        var service = mock(CloudRecordingService.class);
        ObjectProvider<CloudRecordingService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        var lab = mock(OnvifLab.class);
        when(lab.ownedFixtureSession("owner")).thenReturn("fixture");
        when(lab.ownedFixtureSession("other")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        var approved = URI.create("rtsp://127.0.0.1:18554/approved");
        when(lab.ownedFixtureStream("owner", true)).thenReturn(approved);
        var mvc = MockMvcBuilders.standaloneSetup(new OnvifLabCloudRecordingController(lab, new OnvifLabCloudRecorder(provider))).build();
        mvc.perform(post(ROOT + "/grant").requestAttr("onvifActor", "other")
            .contentType("application/json").content("{\"profile\":\"sub\",\"key\":\"some-key\"}"))
            .andExpect(status().isNotFound());
        mvc.perform(get(ROOT + "/clips").requestAttr("onvifActor", "other")
            .param("profile", "main").param("from", "1").param("to", "2")).andExpect(status().isNotFound());
        mvc.perform(post(ROOT + "/start").requestAttr("onvifActor", "owner")
            .contentType("application/json").content("{\"profile\":\"external\"}"))
            .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
        String stream = OnvifLabCloudRecorder.stream("owner", "fixture", true);
        mvc.perform(post(ROOT + "/start").requestAttr("onvifActor", "owner")
            .contentType("application/json").content("{\"profile\":\"sub\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.recording").value(true));
        verify(service).startOnvif(stream, approved.toASCIIString());
        mvc.perform(post(ROOT + "/stop").requestAttr("onvifActor", "owner")
            .contentType("application/json").content("{\"profile\":\"sub\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.recording").value(false));
        verify(service).stopOnvif(stream);
    }
}
