package io.github.lunasaw.voglander.manager.service.impl;

import java.time.LocalDateTime;
import java.util.Collection;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.mapper.DeviceChannelMapper;

/**
 * @author luna
 * @description 针对表【tb_device_channel】的数据库操作Service实现
 * @createDate 2023-12-31 16:19:36
 */
@Service
public class DeviceChannelServiceImpl extends ServiceImpl<DeviceChannelMapper, DeviceChannelDO>
        implements DeviceChannelService {

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateCatalogBatch(Collection<DeviceChannelDO> channels) {
        executeBatch(channels, (session, channel) -> session.getMapper(DeviceChannelMapper.class).update(null,
            catalogFields(channel).eq(DeviceChannelDO::getId, channel.getId())));
    }

    @Override
    public boolean updateCatalogByKey(DeviceChannelDO channel) {
        return update(null, catalogFields(channel)
            .eq(DeviceChannelDO::getDeviceId, channel.getDeviceId())
            .eq(DeviceChannelDO::getChannelId, channel.getChannelId()));
    }

    /**
     * 通知可在目录快照之后先提交。名称等字段仍需落库，状态三字段用行内当前时间一起判断。
     * MySQL 单表 UPDATE 按赋值顺序求值，last_seen_time 放在最后。
     */
    private LambdaUpdateWrapper<DeviceChannelDO> catalogFields(DeviceChannelDO channel) {
        LocalDateTime seen = channel.getLastSeenTime();
        return new LambdaUpdateWrapper<DeviceChannelDO>()
            .set(channel.getName() != null, DeviceChannelDO::getName, channel.getName())
            .set(channel.getExtend() != null, DeviceChannelDO::getExtend, channel.getExtend())
            .set(DeviceChannelDO::getMissingCount, 0)
            .set(DeviceChannelDO::getUpdateTime, channel.getUpdateTime())
            .setSql(channel.getStatus() != null,
                "status = CASE WHEN last_seen_time > {0} THEN status ELSE {1} END", seen, channel.getStatus())
            .setSql(channel.getStatusSource() != null,
                "status_source = CASE WHEN last_seen_time > {0} THEN status_source ELSE {1} END", seen, channel.getStatusSource())
            .setSql(seen != null,
                "last_seen_time = CASE WHEN last_seen_time > {0} THEN last_seen_time ELSE {0} END", seen);
    }
}




