package io.github.lunasaw.voglander.client.domain.device.qo;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.function.BooleanSupplier;

/**
 * @author luna
 * @date 2023/12/30
 */
@Data
public class DeviceRegisterReq {

    // 只在本进程复核入站代次，不从设备报文反序列化，也不写入设备扩展。
    @Getter(AccessLevel.NONE)
    @ToString.Exclude
    private final transient BooleanSupplier currentSession;

    public DeviceRegisterReq() {
        this(null);
    }

    public DeviceRegisterReq(BooleanSupplier currentSession) {
        this.currentSession = currentSession;
    }

    public boolean sessionCurrent() {
        return currentSession == null || currentSession.getAsBoolean();
    }

    /**
     * 设备Id
     */
    private String deviceId;

    /**
     * 注册时间
     */
    private LocalDateTime registerTime;

    /**
     * 注册过期时间
     */
    private Integer expire;

    /**
     * 注册协议
     */
    private String transport;

    /**
     * 设备注册地址当前IP
     */
    private String localIp;

    /**
     * nat转换后看到的IP
     */
    private String remoteIp;

    /**
     * 经过rpotocol转换后的端口
     */
    private Integer remotePort;

    /**
     * 协议类型 {@link DeviceAgreementEnum}
     */
    private Integer type;

    /**
     * 设备种类 {@link io.github.lunasaw.voglander.common.enums.DeviceSubTypeEnum}
     */
    private Integer subType;

    /**
     * 设备协议 {@link io.github.lunasaw.voglander.common.enums.DeviceProtocolEnum}
     */
    private Integer protocol;

}
