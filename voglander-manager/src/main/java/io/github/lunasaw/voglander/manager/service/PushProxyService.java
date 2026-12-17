package io.github.lunasaw.voglander.manager.service;

import java.util.List;

import com.baomidou.mybatisplus.extension.service.IService;
import io.github.lunasaw.voglander.repository.domain.PushProxySyncRow;
import io.github.lunasaw.voglander.repository.domain.PushProxySyncSnapshot;
import io.github.lunasaw.voglander.repository.entity.PushProxyDO;
import io.github.lunasaw.voglander.repository.mapper.PushProxyMapper;

/**
 * 推流代理服务接口
 *
 * @author luna
 * @since 2025-01-23
 */
public interface PushProxyService extends IService<PushProxyDO> {

    default List<PushProxySyncRow> findSyncRows(PushProxyDO filter) {
        return getBaseMapper() instanceof PushProxyMapper mapper ? mapper.selectSyncRows(filter) : List.of();
    }

    /** 状态未变时只读核实。状态改变时返回实际受影响行数。 */
    default int compareAndSetOnlineStatus(PushProxySyncSnapshot snapshot, int status) {
        if (!(getBaseMapper() instanceof PushProxyMapper mapper)) {
            return 0;
        }
        return Integer.valueOf(status).equals(snapshot.row().getOnlineStatus())
            ? mapper.countSyncSnapshot(snapshot) : mapper.compareAndSetOnlineStatus(snapshot, status);
    }
}
