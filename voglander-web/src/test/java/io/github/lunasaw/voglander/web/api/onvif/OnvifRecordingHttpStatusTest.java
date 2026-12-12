package io.github.lunasaw.voglander.web.api.onvif;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class OnvifRecordingHttpStatusTest {
    @Test
    void missingCameraUsesStatusAndPublicReasonOnly() throws Exception {
        var registry = mock(OnvifRegistry.class);
        when(registry.get("missing")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND,
            "ONVIF 设备不存在", new IllegalStateException("private diagnostic")));
        MockMvcBuilders.standaloneSetup(new OnvifCloudRecordingController(registry, null, null, null))
            .setControllerAdvice(new GlobalExceptionHandler()).build()
            .perform(get("/api/v1/onvif/devices/missing/cloud-recording"))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(404))
            .andExpect(jsonPath("$.msg").value("ONVIF 设备不存在"));
    }

    @Test
    void labPreservesMissingSessionAndInvalidLaneStatuses() throws Exception {
        var lab = mock(OnvifLab.class);
        when(lab.ownedFixtureSession("owner")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND,
            "请先启动自己的 ONVIF Lab Server"));
        var mvc = MockMvcBuilders.standaloneSetup(new OnvifLabCloudRecordingController(lab, null))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        String path = "/api/v1/onvif/lab/cloud-recording";
        mvc.perform(get(path).requestAttr("onvifActor", "owner").param("profile", "main"))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(404));
        mvc.perform(post(path + "/start").requestAttr("onvifActor", "owner")
            .contentType(MediaType.APPLICATION_JSON).content("{\"profile\":\"qa\"}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
    }
}
