package io.github.lunasaw.voglander.repository.entity.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_vision_pipeline_checkpoint")
public class VisionPipelineCheckpointDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
    @TableId(type = IdType.INPUT)
    private String checkpointId;
    private String taskId;
    private String executionId;
    private String frameId;
    private String completedNodeId;
    private String imageAssetId;
    private String checkpointStatus;
    private String inputSha256;
    private Long fencingToken;
    private Integer version;
    private LocalDateTime updateTime;
}
