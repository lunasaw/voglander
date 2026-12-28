package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.MonitoringMetricSnapshotDO;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MonitoringMetricSnapshotMapper extends BaseMapper<MonitoringMetricSnapshotDO> {
}
