package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("tb_recording_plan")
public class RecordingPlanDO {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long revision;
    private String protocol;
    private String deviceId;
    private String channelId;
    private String zoneId;
    private String weekdays;
    private String startAt;
    private String endAt;
    private Integer enabled;
    private String runState;
    private String runId;
    private String ownerToken;
    private Long leaseUntil;
    private Long nextDue;
}
