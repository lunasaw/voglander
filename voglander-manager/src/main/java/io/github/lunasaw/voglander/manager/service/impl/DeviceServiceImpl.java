package io.github.lunasaw.voglander.manager.service.impl;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import org.springframework.stereotype.Service;

/**
 * (DeviceDO)表服务实现类
 *
 * @author chenzhangyue
 * @since 2023-12-28 11:11:54
 */
@Service("deviceService")
public class DeviceServiceImpl extends ServiceImpl<DeviceMapper, DeviceDO> implements DeviceService {

    @Override
    public boolean save(DeviceDO device) {
        if (device.getUpdateTime() == null) {
            LocalDateTime now = currentTime();
            device.setUpdateTime(now);
            if (device.getCreateTime() == null) {
                device.setCreateTime(now);
            }
        }
        return super.save(device);
    }

    @Override
    public boolean updateById(DeviceDO device) {
        // 回读的实体会携带旧时间，不能原样写回。
        device.setUpdateTime(currentTime());
        return super.updateById(device);
    }

    private static LocalDateTime currentTime() {
        // PostgreSQL TIMESTAMP 保留微秒，避免驱动舍入导致实体与回读值不一致。
        return LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
    }
}
