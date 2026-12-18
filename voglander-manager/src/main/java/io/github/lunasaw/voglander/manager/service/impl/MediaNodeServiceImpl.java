package io.github.lunasaw.voglander.manager.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction.FillWindow;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.repository.mapper.MediaNodeMapper;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

/**
 * 流媒体节点管理表服务实现类
 *
 * @author luna
 * @since 2025-01-23
 */
@Service("mediaNodeService")
public class MediaNodeServiceImpl extends ServiceImpl<MediaNodeMapper, MediaNodeDO> implements MediaNodeService {

    private static final String OUTSIDE_TRANSACTION =
        "!T(org.springframework.transaction.support.TransactionSynchronizationManager).isActualTransactionActive()";
    private static final String SKIP_FILL = "#result == null || !#fill.beginWrite()";

    @Override
    public MediaNodeDO findByServerId(String serverId) {
        return getOne(new LambdaQueryWrapper<MediaNodeDO>().eq(MediaNodeDO::getServerId, serverId));
    }

    @Override
    @Cacheable(value = "mediaNode", key = "'unique:' + #serverId",
        condition = OUTSIDE_TRANSACTION, unless = SKIP_FILL)
    public MediaNodeDO findCachedByServerId(String serverId, FillWindow<MediaNodeDO> fill) {
        return fill.load(() -> findByServerId(serverId));
    }

    @Override
    @Cacheable(value = "mediaNode", key = "#id", condition = OUTSIDE_TRANSACTION, unless = SKIP_FILL)
    public MediaNodeDO findCachedById(Long id, FillWindow<MediaNodeDO> fill) {
        return fill.load(() -> getById(id));
    }
}
