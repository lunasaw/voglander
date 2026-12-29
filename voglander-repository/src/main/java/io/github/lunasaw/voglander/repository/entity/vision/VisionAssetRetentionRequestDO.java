package io.github.lunasaw.voglander.repository.entity.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_vision_asset_retention_request")
public class VisionAssetRetentionRequestDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
    @TableId(type = IdType.INPUT)
    private String requestId;
    private String assetId;
    private String eventId;
    private String taskId;
    private String requestedPolicy;
    private LocalDateTime graceUntil;
    private String status;
    private Integer attemptCount;
    private LocalDateTime nextRetryAt;
    private String lastError;
    private Long fencingToken;
    private Integer version;
    private LocalDateTime updateTime;
}
