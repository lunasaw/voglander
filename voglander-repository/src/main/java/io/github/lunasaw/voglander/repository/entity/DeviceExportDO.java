package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** Private bounded artifact. No generated toString containing the CSV bytes. */
@Getter
@Setter
@TableName("tb_device_export")
public class DeviceExportDO {
    @TableId(type = IdType.INPUT)
    private String resultId;
    private String taskId;
    private String executionId;
    private int attempt;
    private String ownerId;
    private String state;
    private int rowCount;
    private int byteCount;
    private String sha256;
    private long createdMs;
    private long expiresMs;
    private byte[] content;
}
