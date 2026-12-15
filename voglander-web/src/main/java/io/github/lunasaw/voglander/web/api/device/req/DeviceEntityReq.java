package io.github.lunasaw.voglander.web.api.device.req;

import java.time.LocalDateTime;

import lombok.Getter;
import lombok.Setter;

/** 设备条件查询的 GET 参数。保留原有时间绑定，未提供的条件均为 null。 */
@Getter
@Setter
public class DeviceEntityReq {
    private Long id;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
    private String deviceId;
    private Integer status;
    private String name;
    private String ip;
    private Integer port;
    private LocalDateTime registerTime;
    private LocalDateTime keepaliveTime;
    private String serverIp;
    private Integer type;
    private String extend;
}
