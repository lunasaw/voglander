package io.github.lunasaw.voglander.repository.mapper;

import java.util.List;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.domain.PushProxySyncRow;
import io.github.lunasaw.voglander.repository.domain.PushProxySyncSnapshot;
import io.github.lunasaw.voglander.repository.entity.PushProxyDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 推流代理映射器
 *
 * @author luna
 * @since 2025-01-23
 */
@Mapper
public interface PushProxyMapper extends BaseMapper<PushProxyDO> {

    List<PushProxySyncRow> selectSyncRows(@Param("filter") PushProxyDO filter);

    int countSyncSnapshot(@Param("s") PushProxySyncSnapshot snapshot);

    int compareAndSetOnlineStatus(@Param("s") PushProxySyncSnapshot snapshot, @Param("status") int status);
}
