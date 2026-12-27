package io.github.lunasaw.voglander.client.domain.device.qo;

import lombok.Data;

/**
 * @author luna
 * @date 2024/1/2
 */
@Data
public class DeviceInfoReq {

    private String deviceId;

    /** 成功响应中的设备自报名，只用于补全未命名设备。 */
    private String deviceName;

    private String deviceInfo;
}
