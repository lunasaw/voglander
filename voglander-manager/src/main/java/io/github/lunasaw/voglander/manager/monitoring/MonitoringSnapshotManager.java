package io.github.lunasaw.voglander.manager.monitoring;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import io.github.lunasaw.voglander.common.enums.monitoring.MonitoringDataState;
import io.github.lunasaw.voglander.repository.entity.MonitoringMetricSnapshotDO;
import io.github.lunasaw.voglander.repository.mapper.MonitoringMetricSnapshotMapper;
import io.github.lunasaw.voglander.repository.monitoring.MonitoringEventStore;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class MonitoringSnapshotManager {
    private final MonitoringMetricSnapshotMapper mapper;
    private final MonitoringEventStore events;

    public record Sample(String batchId, String metricKey, BigDecimal value, MonitoringDataState state,
                         String source, long observedAt, LocalDateTime writtenAt, String reason) {}

    public record Snapshot(String metricKey, Double value, String state, Long observedAt, String source, String scope,
                           String deviceId, String channelId, String nodeId, String reason) {}

    public record Filter(Collection<String> metricKeys, long from, long to, String scope, String deviceId,
                         String channelId, String nodeId) {}

    public long countEvents(long from, long to) {
        return events.countBySearchTime(from, to);
    }

    public void insert(Sample sample) {
        MonitoringMetricSnapshotDO row = new MonitoringMetricSnapshotDO();
        row.setBatchId(sample.batchId());
        row.setMetricKey(sample.metricKey());
        row.setValue(sample.value());
        row.setState(sample.state().name());
        row.setObservedAt(sample.observedAt());
        row.setWrittenAt(sample.writtenAt());
        // writtenAt is a compatibility field. The active table persists created_at instead.
        row.setCreatedAt(sample.writtenAt());
        row.setSource(sample.source());
        row.setScope("SYSTEM");
        row.setDimensions(JSON.toJSONString(Map.of("scope", "SYSTEM")));
        row.setReason(sample.reason());
        if (mapper.insert(row) != 1) {
            throw new IllegalStateException("Failed to insert monitoring snapshot for " + sample.metricKey());
        }
    }

    public List<Snapshot> select(Filter filter) {
        var wrapper = new LambdaQueryWrapper<MonitoringMetricSnapshotDO>()
            .in(MonitoringMetricSnapshotDO::getMetricKey, filter.metricKeys())
            .ge(MonitoringMetricSnapshotDO::getObservedAt, filter.from())
            .lt(MonitoringMetricSnapshotDO::getObservedAt, filter.to())
            .orderByAsc(MonitoringMetricSnapshotDO::getObservedAt)
            .eq(filter.scope() != null, MonitoringMetricSnapshotDO::getScope, filter.scope())
            .eq(filter.deviceId() != null, MonitoringMetricSnapshotDO::getDeviceId, filter.deviceId())
            .eq(filter.channelId() != null, MonitoringMetricSnapshotDO::getChannelId, filter.channelId())
            .eq(filter.nodeId() != null, MonitoringMetricSnapshotDO::getNodeId, filter.nodeId());
        return mapper.selectList(wrapper).stream().map(row -> new Snapshot(row.getMetricKey(), row.getValue(),
            row.getState(), row.getObservedAt(), row.getSource(), row.getScope(), row.getDeviceId(), row.getChannelId(),
            row.getNodeId(), row.getReason())).toList();
    }

    public void deleteBefore(long cutoff) {
        mapper.delete(new LambdaQueryWrapper<MonitoringMetricSnapshotDO>().lt(MonitoringMetricSnapshotDO::getObservedAt, cutoff));
    }
}
