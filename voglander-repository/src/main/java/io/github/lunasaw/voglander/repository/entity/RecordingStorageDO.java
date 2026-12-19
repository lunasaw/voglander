package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_recording_storage")
public class RecordingStorageDO {
    @TableId(type = IdType.INPUT)
    private String bindingKey;
    private String nodeId;
    private Long revision;
    private Integer retentionDays;
    private Integer enabled;
    private Long nextDue;
    private String scanAfter;
    private Long lastSlot;
    private String ownerToken;
    private Long leaseUntil;
    private String pendingKey;
    private Long runRevision;
    private String runState;
    private Long deletedCount;
    private Long deletedBytes;
    private Long failedCount;
}
