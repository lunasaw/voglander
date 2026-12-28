package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("tb_monitor_metric_snapshot")
public class MonitoringMetricSnapshotDO implements Serializable {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String batchId;
    private String metricKey;
    private BigDecimal value;
    private String state;
    private Long observedAt;
    private LocalDateTime writtenAt;
    private String source;
    private String scope;
    private String deviceId;
    private String channelId;
    private String nodeId;
    private String dimensions;
    private String reason;
}
