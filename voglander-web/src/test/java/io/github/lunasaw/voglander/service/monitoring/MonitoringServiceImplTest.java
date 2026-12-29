package io.github.lunasaw.voglander.service.monitoring;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.monitoring.MonitoringSnapshotManager;
import io.github.lunasaw.voglander.repository.entity.MonitoringMetricSnapshotDO;
import io.github.lunasaw.voglander.repository.mapper.MonitoringMetricSnapshotMapper;
import io.github.lunasaw.voglander.repository.monitoring.MonitoringEventStore;

class MonitoringServiceImplTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-29T00:10:00.123Z"), ZoneOffset.UTC);
    private static final String KEY = "event.recent_count";
    private final MonitoringMetricSnapshotMapper mapper = mock(MonitoringMetricSnapshotMapper.class);
    private final DataSource source = mock(DataSource.class);
    private final DeviceManager devices = mock(DeviceManager.class);
    private final MonitoringEventStore events = new MonitoringEventStore(source,
        new StaticListableBeanFactory().getBeanProvider(JdbcTemplate.class));
    private final MonitoringServiceImpl service = new MonitoringServiceImpl(new MonitoringSnapshotManager(mapper, events), devices,
        mock(DeviceChannelManager.class), mock(MediaSessionManager.class), mock(MediaNodeManager.class),
        mock(AlarmManager.class), CLOCK);

    @BeforeAll
    static void registerColumns() {
        new MybatisConfiguration().addMapper(MonitoringMetricSnapshotMapper.class);
    }

    @Test
    void samplesOneBatchWithHalfOpenSearchTimeWindow() throws Exception {
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var result = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT COUNT(*) FROM tb_event WHERE search_at >= ? AND search_at < ?"))
            .thenReturn(statement);
        when(statement.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(true, false);
        when(result.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(result.getLong(1)).thenReturn(7L);
        when(devices.count()).thenReturn(3L);
        when(devices.countByStatus(1)).thenReturn(2L);
        when(mapper.insert(any())).thenReturn(1);

        service.sample();

        verify(statement).setString(1, "2026-12-28T23:55:00.123000000Z");
        verify(statement).setString(2, "2026-12-29T00:10:00.123000000Z");
        var rows = insertedRows();
        assertEquals(1, rows.stream().map(MonitoringMetricSnapshotDO::getBatchId).distinct().count());
        assertNotNull(rows.get(0).getBatchId());
        assertEquals(66.67, rows.get(0).getValue());
        var event = rows.get(7);
        assertEquals(KEY, event.getMetricKey());
        assertEquals(7D, event.getValue());
        assertEquals("FRESH", event.getState());
        assertEquals(CLOCK.millis(), event.getObservedAt());
        assertEquals(LocalDateTime.now(CLOCK), event.getWrittenAt());
        rows.forEach(row -> assertEquals(LocalDateTime.now(CLOCK), row.getCreatedAt()));
        assertEquals("SYSTEM", event.getScope());
        assertEquals("event", event.getSource());
    }

    @Test
    void failedEventReadKeepsOtherSourcesAndInvalidatesCachedQueries() throws Exception {
        when(source.getConnection()).thenThrow(new IllegalStateException("unavailable"));
        when(mapper.insert(any())).thenReturn(1);
        var query = new MonitoringService.Query(0, CLOCK.millis() + 1, null, null, null, null, List.of(KEY));
        var page = new MonitoringService.SnapshotQuery(KEY, query, 1, 5);
        assertEquals("UNKNOWN", service.dashboard(query).freshness().state());
        assertEquals(0, service.snapshots(page).total());

        service.sample();

        var rows = insertedRows();
        assertEquals(0D, rows.get(1).getValue());
        var event = rows.get(7);
        assertNull(event.getValue());
        assertEquals("UNAVAILABLE", event.getState());
        assertEquals("事件来源读取失败", event.getReason());
        when(mapper.selectList(any())).thenReturn(List.of(event));
        assertEquals("UNAVAILABLE", service.dashboard(query).freshness().state());
        assertNull(service.snapshots(page).items().get(0).observedAt());
    }

    @Test
    void zeroRowsOnSecondInsertAbortsTheBatchAndAllowsAFreshSample() {
        when(mapper.insert(any())).thenReturn(1, 0, 1);
        assertThrows(IllegalStateException.class, service::sample);
        var failed = ArgumentCaptor.forClass(MonitoringMetricSnapshotDO.class);
        verify(mapper, times(2)).insert(failed.capture());

        clearInvocations(mapper);
        service.sample();
        var next = insertedRows();
        assertNotEquals(failed.getValue().getBatchId(), next.get(0).getBatchId());
        assertEquals(1, next.stream().map(MonitoringMetricSnapshotDO::getBatchId).distinct().count());
    }

    @Test
    void dashboardsAndPagesPreserveWindowOrderingFreshnessAndRetention() {
        long now = CLOCK.millis();
        var query = new MonitoringService.Query(now - 90_000, now, null, null, null, null, List.of(KEY));
        var page = new MonitoringService.SnapshotQuery(KEY, query, 2, 1);
        var first = snapshot(now - 80_000, 2D);
        var last = snapshot(now - 46_000, 3D);
        last.setDeviceId("device1");
        when(mapper.selectList(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<?> filter = invocation.getArgument(0);
            String sql = filter.getSqlSegment();
            assertTrue(sql.contains("metric_key IN") && sql.contains("observed_at >=")
                && sql.contains("observed_at < ") && sql.endsWith("ORDER BY observed_at ASC"), sql);
            assertEquals(Set.of(KEY, query.from(), query.to()), Set.copyOf(filter.getParamNameValuePairs().values()));
            return List.of(first, last);
        });
        var dashboard = service.dashboard(query);
        assertEquals("STALE", dashboard.freshness().state());
        assertEquals(3D, dashboard.metrics().get(0).value());
        assertEquals("device1", dashboard.metrics().get(0).dimensions().get("deviceId"));
        assertEquals(List.of(2D, 3D), dashboard.trends().get(0).points().stream()
            .map(MonitoringService.TrendPoint::value).toList());
        var result = service.snapshots(page);
        assertEquals(2L, result.total());
        assertEquals(List.of(dashboard.metrics().get(0)), result.items());
        assertSame(dashboard, service.dashboard(query));
        assertSame(result, service.snapshots(page));

        when(mapper.delete(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<?> filter = invocation.getArgument(0);
            assertTrue(filter.getSqlSegment().contains("observed_at < "));
            assertEquals(List.of(now - Duration.ofDays(7).toMillis()), List.copyOf(filter.getParamNameValuePairs().values()));
            return 1;
        });
        service.cleanup();
        verify(mapper).delete(any());
        assertNotSame(dashboard, service.dashboard(query));
        assertNotSame(result, service.snapshots(page));
    }

    private List<MonitoringMetricSnapshotDO> insertedRows() {
        var captor = ArgumentCaptor.forClass(MonitoringMetricSnapshotDO.class);
        verify(mapper, times(8)).insert(captor.capture());
        return captor.getAllValues();
    }

    private static MonitoringMetricSnapshotDO snapshot(long observedAt, double value) {
        var row = new MonitoringMetricSnapshotDO();
        row.setMetricKey(KEY);
        row.setSource("event");
        row.setObservedAt(observedAt);
        row.setValue(value);
        row.setState("FRESH");
        return row;
    }
}
