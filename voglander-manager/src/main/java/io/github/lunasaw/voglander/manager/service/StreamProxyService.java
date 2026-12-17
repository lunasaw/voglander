package io.github.lunasaw.voglander.manager.service;

import com.baomidou.mybatisplus.extension.service.IService;
import io.github.lunasaw.voglander.repository.mapper.StreamProxyMapper;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import io.github.lunasaw.voglander.repository.entity.StreamProxyDO;

/**
 * 拉流代理服务接口
 *
 * @author luna
 * @since 2025-01-23
 */
public interface StreamProxyService extends IService<StreamProxyDO> {

    /** 即便同一秒内原键再次上线、字段值未变，也要在同一事务内更新代次。 */
    @Transactional(rollbackFor = Exception.class)
    default boolean writeLifecycle(StreamProxyDO change, String operation) {
        var mapper = (StreamProxyMapper) getBaseMapper();
        Long id = change.getId();
        if (operation != null && (mapper.lockTarget(id) == null
            || mapper.registered(id, UUID.randomUUID().toString(), operation) != 1)) {
            return false;
        }
        if (mapper.updateById(change) != 1) {
            throw new IllegalStateException("拉流代理更新失败");
        }
        if (operation == null && (Integer.valueOf(1).equals(change.getOnlineStatus()) || change.getProxyKey() != null)
            && mapper.registered(id, UUID.randomUUID().toString(), null) != 1) {
            throw new IllegalStateException("拉流代理代次缺失");
        }
        return true;
    }
}
