package io.github.lunasaw.voglander.manager.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import io.github.lunasaw.voglander.manager.service.MonitoringMetricSnapshotService;
import io.github.lunasaw.voglander.repository.entity.MonitoringMetricSnapshotDO;
import io.github.lunasaw.voglander.repository.mapper.MonitoringMetricSnapshotMapper;
import org.springframework.stereotype.Service;

@Service
public class MonitoringMetricSnapshotServiceImpl extends ServiceImpl<MonitoringMetricSnapshotMapper, MonitoringMetricSnapshotDO>
    implements MonitoringMetricSnapshotService {
}
