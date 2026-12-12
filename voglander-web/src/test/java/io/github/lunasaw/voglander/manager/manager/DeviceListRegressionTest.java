package io.github.lunasaw.voglander.manager.manager;

import java.util.List;
import java.util.stream.LongStream;

import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeviceListRegressionTest {
    @Mock private DeviceService service;
    @Spy private DeviceAssembler assembler = new DeviceAssembler();
    @InjectMocks private DeviceManager manager;

    @Test
    void listDoesNotUseOrTruncateToPageLimit() {
        List<DeviceDO> records = LongStream.rangeClosed(1, 1001).mapToObj(id -> {
            DeviceDO row = new DeviceDO();
            row.setId(id);
            return row;
        }).toList();
        when(service.list(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(records);
        var result = manager.listDeviceDTO(null);
        assertEquals(1001, result.size());
        assertEquals(1001L, result.get(1000).getId());
        assertThrows(IllegalArgumentException.class, () -> manager.getPage(new DeviceDTO(), 1, 1001));
    }
}
