package io.github.lunasaw.voglander.web.api.ptz;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import com.luna.common.dto.ResultDTOUtils;
import io.github.lunasaw.voglander.client.service.device.Gb28181DeviceCommandService;

import io.github.lunasaw.voglander.client.service.device.DeviceCommandService;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.web.api.ptz.assembler.PtzWebAssembler;
import io.github.lunasaw.voglander.web.api.ptz.controller.PtzController;
import io.github.lunasaw.voglander.web.api.ptz.domain.PresetReq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("PTZ 预置位")
@ExtendWith(MockitoExtension.class)
class PtzControllerPresetTest {

    @Mock
    private DeviceCommandService deviceCommandService;
    @Mock
    private Gb28181DeviceCommandService gbCommandService;
    @Mock
    private PtzWebAssembler      ptzWebAssembler;

    @InjectMocks
    private PtzController        controller;

    @Test
    @DisplayName("合法的预置位设置可以下发")
    void validPresetCanBeDispatched() {
        PresetReq req = new PresetReq();
        req.setDeviceId("dev1");
        req.setChannelId("ch1");
        req.setAction("SET");
        req.setPresetId(1);

        when(gbCommandService.controlPreset("dev1", "ch1", "SET", 1)).thenReturn(ResultDTOUtils.success());

        AjaxResult<Boolean> result = controller.preset(req);

        assertTrue(result.isSuccess(), "合法预置位请求应可下发");
        verify(gbCommandService).controlPreset("dev1", "ch1", "SET", 1);
    }
}
