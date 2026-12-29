package io.github.lunasaw.voglander.repository.entity.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_vision_orchestration_revision")
public class VisionOrchestrationRevisionDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
    @TableId(type = IdType.INPUT)
    private String revisionId;
    private String orchestrationId;
    private Integer revisionNo;
    private String state;
    private String graphJson;
    private String compiledPlanJson;
    private String graphSha256;
    private String planSha256;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime publishedAt;
    private LocalDateTime revokedAt;
    private Integer version;
}
