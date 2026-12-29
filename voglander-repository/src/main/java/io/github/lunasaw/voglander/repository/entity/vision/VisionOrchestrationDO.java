package io.github.lunasaw.voglander.repository.entity.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_vision_orchestration")
public class VisionOrchestrationDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
    @TableId(type = IdType.INPUT)
    private String orchestrationId;
    private String ownerType;
    private String ownerId;
    private String organizationId;
    private String name;
    private String description;
    private Integer draftRevision;
    private String publishedRevisionId;
    private String state;
    private Integer version;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
