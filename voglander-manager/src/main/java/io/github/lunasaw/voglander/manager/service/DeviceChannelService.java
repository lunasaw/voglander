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

    /** 更新目录元数据，仅在写入时仍符合时间顺序的情况下更新状态。 */
    void updateCatalogBatch(Collection<DeviceChannelDO> channels);

    /** 唯一键冲突后按业务键匹配，沿用批量更新的时间条件。 */
    boolean updateCatalogByKey(DeviceChannelDO channel);

    /**
     * 目录新增使用同一事务的保存点。唯一键冲突只撤销本次插入，允许 Manager 在原事务内转为更新。
     * 其他异常继续向外抛出，回滚整个目录批次。
     */
    @Transactional(propagation = Propagation.NESTED, rollbackFor = Exception.class)
    default boolean saveCatalogBatch(Collection<DeviceChannelDO> channels) {
        return saveBatch(channels);
    }
}
