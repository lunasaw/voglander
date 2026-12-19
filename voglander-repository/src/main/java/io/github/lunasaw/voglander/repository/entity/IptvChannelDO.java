package io.github.lunasaw.voglander.repository.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("tb_iptv_channel")
public class IptvChannelDO {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String channelId;
    private String name;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String logo;
    private String countryCode;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
