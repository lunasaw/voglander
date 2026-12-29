package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.github.lunasaw.voglander.repository.sql.MonitoringDimensionsTypeHandler;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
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
    @TableField(typeHandler = MonitoringDimensionsTypeHandler.class)
    private String dimensions;
    private String reason;
    private LocalDateTime createdAt;

    /** Compatibility fields used by the older service implementation. They are
     * intentionally excluded from the active V1 snapshot table mapping. */
    @TableField(exist = false)
    private String batchId;
    @TableField(exist = false)
    private LocalDateTime writtenAt;
    @TableField(exist = false)
    private String scope;
    @TableField(exist = false)
    private String deviceId;
    @TableField(exist = false)
    private String channelId;
    @TableField(exist = false)
    private String nodeId;

    public void setValue(Double value) {
        this.value = value;
    }

    public void setValue(BigDecimal value) {
        this.value = value == null ? null : value.doubleValue();
    }
}
