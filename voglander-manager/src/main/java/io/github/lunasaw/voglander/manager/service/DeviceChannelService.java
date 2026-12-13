package io.github.lunasaw.voglander.manager.service;

import java.util.Collection;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.extension.service.IService;

import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;

/**
 * @author luna
 * @description 针对表【tb_device_channel】的数据库操作Service
 * @createDate 2023-12-31 16:19:36
 */
public interface DeviceChannelService extends IService<DeviceChannelDO> {

    /**
     * 目录新增使用同一事务的保存点。唯一键冲突只撤销本次插入，允许 Manager 在原事务内转为更新。
     * 其他异常继续向外抛出，回滚整个目录批次。
     */
    @Transactional(propagation = Propagation.NESTED, rollbackFor = Exception.class)
    default boolean saveCatalogBatch(Collection<DeviceChannelDO> channels) {
        return saveBatch(channels);
    }
}
