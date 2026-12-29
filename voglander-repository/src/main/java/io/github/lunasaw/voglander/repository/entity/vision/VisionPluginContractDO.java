package io.github.lunasaw.voglander.repository.entity.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_vision_plugin_contract")
public class VisionPluginContractDO implements Serializable {
    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
    @TableId(type = IdType.INPUT)
    private String contractId;
    private String siteKey;
    private String pluginId;
    private String pluginVersion;
    private String manifestSha256;
    private String executorType;
    private String entrypoint;
    private String portsJson;
    private String configSchemaJson;
    private String inputSchemaJson;
    private String outputSchemaJson;
    private String capabilitiesJson;
    private String contractSha256;
    private LocalDateTime createdAt;
}
