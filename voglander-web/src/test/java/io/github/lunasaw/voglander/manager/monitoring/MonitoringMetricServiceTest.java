package io.github.lunasaw.voglander.manager.monitoring;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.baomidou.mybatisplus.core.conditions.Wrapper;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AlarmService;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.manager.service.MediaSessionService;
import io.github.lunasaw.voglander.manager.service.MonitoringMetricSnapshotService;
import io.github.lunasaw.voglander.repository.entity.MonitoringMetricSnapshotDO;
import io.github.lunasaw.voglander.repository.monitoring.MonitoringEventStore;
import io.github.lunasaw.voglander.web.api.monitoring.MonitoringController;

class MonitoringMetricServiceTest {
    private static final String COUNT_RECEIVED = "SELECT COUNT(*) FROM tb_event WHERE received_at >= ?";
    private final MonitoringMetricSnapshotService snapshots = mock(MonitoringMetricSnapshotService.class);
    private final StaticListableBeanFactory beans = new StaticListableBeanFactory();
    private final MonitoringMetricService metrics = new MonitoringMetricService(snapshots,
        mock(DeviceService.class), mock(DeviceChannelService.class), mock(MediaSessionService.class),
        mock(MediaNodeService.class), mock(AlarmService.class),
        new MonitoringEventStore(mock(DataSource.class), beans.getBeanProvider(JdbcTemplate.class)),
        beans.getBeanProvider(StringRedisTemplate.class));

    @BeforeEach
    void acceptSnapshotWrites() {
        when(snapshots.save(any())).thenReturn(true);
    }

    @Test
    void samplesReceivedEventsSinceYesterdayAndReadsThemThroughHttp() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        beans.addBean("jdbc", jdbc);
        when(jdbc.queryForObject(eq(COUNT_RECEIVED), eq(Long.class), anyString())).thenReturn(17L);
        long before = System.currentTimeMillis();
        metrics.sampleNow();
        long after = System.currentTimeMillis();

        var cutoff = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(eq(COUNT_RECEIVED), eq(Long.class), cutoff.capture());
        assertEquals(30, cutoff.getValue().length());
        long sampledAt = Instant.parse(cutoff.getValue()).plus(Duration.ofDays(1)).toEpochMilli();
        assertTrue(sampledAt >= before && sampledAt <= after);
        var event = eventRow();
        assertEquals(17D, event.getValue());
        assertEquals("FRESH", event.getState());

        when(snapshots.list(ArgumentMatchers.<Wrapper<MonitoringMetricSnapshotDO>>any())).thenReturn(List.of(event));
        var viewer = new UserDTO();
        viewer.setPermissions(List.of(MonitoringController.REQUIRED_PERMISSION));
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("viewer")).thenReturn(viewer);
        var mvc = MockMvcBuilders.standaloneSetup(new MonitoringController(auth, metrics)).build();
        mvc.perform(get("/api/v1/monitoring/metrics/event.recent_count/snapshots")
                .header("Authorization", "Bearer viewer").param("range", "15m"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.metric.metricKey").value("event.recent_count"))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.items[0].value").value(17D))
            .andExpect(jsonPath("$.data.items[0].observedAt").value(event.getObservedAt()));
    }

    @Test
    void missingJdbcTemplateOnlyDegradesTheEventSource() {
        metrics.sampleNow();
        var event = eventRow();
        assertEquals("UNKNOWN", event.getState());
        assertNull(event.getValue());
        assertEquals("事件数据源未配置", event.getReason());
    }

    private MonitoringMetricSnapshotDO eventRow() {
        var rows = ArgumentCaptor.forClass(MonitoringMetricSnapshotDO.class);
        verify(snapshots, times(8)).save(rows.capture());
        assertEquals("FRESH", rows.getAllValues().get(1).getState());
        assertEquals("event.recent_count", rows.getValue().getMetricKey());
        return rows.getValue();
    }
}
