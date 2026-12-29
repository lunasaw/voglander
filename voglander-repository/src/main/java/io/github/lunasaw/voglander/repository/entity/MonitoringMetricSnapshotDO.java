package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/** Persisted observation of one monitoring metric. */
@Data
@TableName("tb_monitoring_metric_snapshot")
public class MonitoringMetricSnapshotDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;

    @TableId(type = IdType.AUTO)
    private Long id;
    private String metricKey;
    private Double value;
    private String state;
    private Long observedAt;
    private Long delayMs;
    private String source;
    private String dimensions;
    private String reason;
    private LocalDateTime createdAt;
}
