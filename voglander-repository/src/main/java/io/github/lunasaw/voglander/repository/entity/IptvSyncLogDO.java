package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("tb_iptv_sync_log")
public class IptvSyncLogDO {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String taskId;
    private String executionId;
    private String syncType;
    private String triggerType;
    private String status;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private LocalDateTime scheduledFor;
    private Integer activeSlot;
    private Integer addedCount;
    private Integer updatedCount;
    private Integer skippedCount;
    private String errorMessage;
    private String syncDetails;
    private Integer revision;
}
