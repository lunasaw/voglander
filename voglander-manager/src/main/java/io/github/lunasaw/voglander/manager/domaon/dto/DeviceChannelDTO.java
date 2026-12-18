package io.github.lunasaw.voglander.manager.domaon.dto;

import io.github.lunasaw.voglander.client.domain.device.qo.DeviceChannelReq;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import lombok.Data;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * @author luna
 * @date 2023/12/31
 */
@Data
public class DeviceChannelDTO {

    private Long id;
    /**
     * 创建时间
     */
    private LocalDateTime createTime;
    /**
     * 修改时间
     */
    private LocalDateTime updateTime;
    /**
     * 状态 1在线 0离线
     */
    private Integer status;
    /**
     * 通道Id
     */
    private String channelId;
    /**
     * 设备ID
     */
    private String deviceId;
    /**
     * 通道名称
     */
    private String name;
    /**
     * 扩展字段
     */
    private String extend;


    private ExtendInfo extendInfo;

    /**
     * 通道最近一次被目录/会话感知的时间（1.0.4）
     */
    private LocalDateTime lastSeenTime;

    /**
     * 当前 status 的来源（1.0.4）
     */
    private String statusSource;

    /**
     * 连续目录响应未出现次数（1.0.4 Stage 4）
     */
    private Integer missingCount;

    /** @deprecated 改用 {@link DeviceChannelAssembler#fromEntity} */
    @Deprecated
    public static DeviceChannelDTO convertDTO(DeviceChannelDO deviceChannelDO) {
        return DeviceChannelAssembler.fromEntity(deviceChannelDO);
    }

    /** @deprecated 改用 {@link DeviceChannelAssembler#toLegacyEntity} */
    @Deprecated
    public static DeviceChannelDO convertDO(DeviceChannelDTO dto) {
        return DeviceChannelAssembler.toLegacyEntity(dto);
    }

    public static DeviceChannelDTO req2dto(DeviceChannelReq req) {
        if (req == null) {
            return null;
        }
        DeviceChannelDTO dto = new DeviceChannelDTO();
        dto.setStatus(DeviceConstant.Status.ONLINE);
        dto.setDeviceId(req.getDeviceId());
        dto.setName(req.getChannelName());
        dto.setChannelId(req.getChannelId());
        ExtendInfo extendInfo = new ExtendInfo();
        extendInfo.setChannelInfo(req.getChannelInfo());
        dto.setExtendInfo(extendInfo);

        return dto;
    }

    @Data
    public static class ExtendInfo {
        /**
         * 设备通道信息
         */
        private String channelInfo;
    }

    // ================ 时间转换领域方法 ================


    /**
     * 获取创建时间的毫秒级时间戳
     *
     * @return unix时间戳（毫秒级）
     */
    public Long createTimeToEpochMilli() {
        return createTime != null ? createTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : null;
    }

    /**
     * 获取更新时间的毫秒级时间戳
     *
     * @return unix时间戳（毫秒级）
     */
    public Long updateTimeToEpochMilli() {
        return updateTime != null ? updateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : null;
    }
}
