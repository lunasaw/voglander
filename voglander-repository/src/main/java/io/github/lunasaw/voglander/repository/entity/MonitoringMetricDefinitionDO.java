package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("tb_monitor_metric_definition")
public class MonitoringMetricDefinitionDO implements Serializable {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String metricKey;
    private String displayName;
    private String valueType;
    private String unit;
    private String source;
    private Integer samplingIntervalSeconds;
    private Integer freshnessSlaSeconds;
    private Integer enabled;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
