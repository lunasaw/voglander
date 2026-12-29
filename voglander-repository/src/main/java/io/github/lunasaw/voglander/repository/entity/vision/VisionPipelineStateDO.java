package io.github.lunasaw.voglander.repository.entity.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_vision_pipeline_state")
public class VisionPipelineStateDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
    @TableId(type = IdType.INPUT)
    private String stateId;
    private String taskId;
    private String nodeId;
    private String stateKey;
    private String valueType;
    private String valueJson;
    private String valueSha256;
    private LocalDateTime lastObservedAt;
    private LocalDateTime lastTransitionAt;
    private String lastEventId;
    private Long fencingToken;
    private Long version;
    private LocalDateTime updateTime;
}
