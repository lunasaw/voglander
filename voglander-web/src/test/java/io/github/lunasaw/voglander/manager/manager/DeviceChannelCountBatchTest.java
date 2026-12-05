package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;

@ExtendWith(MockitoExtension.class)
class DeviceChannelCountBatchTest {
    @InjectMocks DeviceChannelManager manager;
    @Mock DeviceChannelService channels;

    @Test
    void noIdsSkipsDatabase() {
        assertTrue(manager.countByDeviceIds(Arrays.asList(null, "")).isEmpty());
        assertTrue(manager.countByDeviceIds(null).isEmpty());
        verifyNoInteractions(channels);
    }

    @Test
    void perDeviceResultsAndBoundedGroupQueries() {
        when(channels.listMaps(org.mockito.ArgumentMatchers.<QueryWrapper<io.github.lunasaw.voglander.repository.entity.DeviceChannelDO>>any())).thenAnswer(invocation -> {
            QueryWrapper<?> query = invocation.getArgument(0);
            assertEquals("device_id,COUNT(*) AS channel_count", query.getSqlSelect());
            assertTrue(query.getSqlSegment().contains("GROUP BY device_id"));
            var args = query.getParamNameValuePairs().values();
            assertTrue(args.size() <= 500);
            return args.stream().map(id -> Map.<String,Object>of("device_id", id, "channel_count", 2L)).toList();
        });
        var ids = IntStream.range(0, 501).mapToObj(i -> "camera-" + i).toList();
        var map = manager.countByDeviceIds(ids);
        assertEquals(501, map.size());
        assertEquals(2L, map.get("camera-0"));
        assertEquals(2L, map.get("camera-500"));
        verify(channels, times(2)).listMaps(org.mockito.ArgumentMatchers.<QueryWrapper<io.github.lunasaw.voglander.repository.entity.DeviceChannelDO>>any());
    }
}
