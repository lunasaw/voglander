package io.github.lunasaw.voglander.repository.entity.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_vision_pipeline_task")
public class VisionPipelineTaskDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
    @TableId(type = IdType.INPUT)
    private String taskId;
    private String orchestrationId;
    private String releaseId;
    private String releaseSha256;
    private String planSha256;
    private String deviceId;
    private String channelId;
    private String deviceNameSnapshot;
    private String channelNameSnapshot;
    private Integer intervalSeconds;
    private Integer frameTtlSeconds;
    private String transitionRetention;
    private String latestAssetId;
    private LocalDateTime latestFrameAt;
    private Long lastFrameSeq;
    private String sourceMode;
    private String runtimeHealth;
    private Integer consecutiveInvalidFrames;
    private LocalDateTime lastInvalidAt;
    private String lastErrorCode;
    private String blockedReason;
    private Long fencingToken;
    private Integer version;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
