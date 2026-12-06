package io.github.lunasaw.voglander.web.api;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceQueryDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.assembler.DeviceWebAssembler;

/**
 * DeviceController#getPage 纯 Mockito 单元测试（S1）。
 *
 * <p>
 * 验证：请求转 DeviceQueryDTO 后调 Manager 分页；批量回填 channelCount；包装为 total + items。
 * </p>
 *
 * @author luna
 */
@ExtendWith(MockitoExtension.class)
class DeviceControllerGetPageTest {

    @InjectMocks
    DeviceController          controller;
    @Mock
    DeviceManager             deviceManager;
    @Mock
    DeviceChannelManager      deviceChannelManager;
    @Mock
    DeviceWebAssembler        deviceWebAssembler;
    @Mock
    DeviceSubscriptionManager deviceSubscriptionManager;

    MockMvc                   mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void getPage_returnsTotalAndItemsWithChannelCount() throws Exception {
        DeviceDTO dto = new DeviceDTO();
        dto.setId(1L);
        dto.setDeviceId("34020000001320000001");
        dto.setStatus(1);
        dto.setType(1);

        Page<DeviceDTO> page = new Page<>(1, 10);
        DeviceDTO noChannels = new DeviceDTO();
        noChannels.setId(2L);
        noChannels.setDeviceId("34020000001320000002");
        noChannels.setStatus(1);
        noChannels.setType(1);
        var deviceIds = java.util.List.of(dto.getDeviceId(), noChannels.getDeviceId());
        page.setRecords(java.util.List.of(dto, noChannels));
        page.setTotal(2L);

        when(deviceWebAssembler.pageReqToQueryDto(any())).thenReturn(new DeviceQueryDTO());
        when(deviceManager.getPage(any(DeviceQueryDTO.class), anyInt(), anyInt())).thenReturn(page);
        when(deviceChannelManager.countByDeviceIds(deviceIds))
            .thenReturn(java.util.Map.of("34020000001320000001", 3L));
        when(deviceSubscriptionManager.listByDeviceIds(anyList())).thenReturn(java.util.Collections.emptyList());

        mvc.perform(post("/api/v1/device/getPage")
            .param("page", "1").param("size", "10")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":1}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(2))
            .andExpect(jsonPath("$.data.items[0].deviceId").value("34020000001320000001"))
            .andExpect(jsonPath("$.data.items[0].channelCount").value(3))
            .andExpect(jsonPath("$.data.items[1].channelCount").value(0))
            .andExpect(jsonPath("$.data.items[0].statusName").value("在线"));

        verify(deviceChannelManager).countByDeviceIds(deviceIds);
        verify(deviceChannelManager, never()).countByDeviceId(anyString());
    }

    @Test
    void getPage_emptyResult_returnsZeroTotal() throws Exception {
        Page<DeviceDTO> page = new Page<>(1, 10);
        page.setRecords(java.util.Collections.emptyList());
        page.setTotal(0L);

        when(deviceWebAssembler.pageReqToQueryDto(any())).thenReturn(new DeviceQueryDTO());
        when(deviceManager.getPage(any(DeviceQueryDTO.class), anyInt(), anyInt())).thenReturn(page);

        mvc.perform(post("/api/v1/device/getPage")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(0));

        verifyNoInteractions(deviceChannelManager);
    }
}
