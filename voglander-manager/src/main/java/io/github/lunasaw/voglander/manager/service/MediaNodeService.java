package io.github.lunasaw.voglander.manager.service;

import com.baomidou.mybatisplus.extension.service.IService;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction.FillWindow;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;

/**
 * 流媒体节点管理表服务接口
 *
 * @author luna
 * @since 2025-01-23
 */
public interface MediaNodeService extends IService<MediaNodeDO> {

    MediaNodeDO findByServerId(String serverId);

    MediaNodeDO findCachedByServerId(String serverId, FillWindow<MediaNodeDO> fill);

    MediaNodeDO findCachedById(Long id, FillWindow<MediaNodeDO> fill);
}
