package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvExecution;
import io.github.lunasaw.voglander.repository.entity.IptvSyncLogDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface IptvSyncLogMapper extends BaseMapper<IptvSyncLogDO> {
    IptvSyncLogDO latestVersion();

    List<IptvSyncLogDO> selectPageByStatus(@Param("status") String status, @Param("offset") long offset,
        @Param("size") int size);

    int owns(@Param("claim") IptvExecution claim, @Param("now") LocalDateTime now);

    int enter(@Param("claim") IptvExecution claim, @Param("now") LocalDateTime now);

    String lockExecution(@Param("claim") IptvExecution claim, @Param("now") LocalDateTime now);

    int saveProgress(@Param("claim") IptvExecution claim, @Param("now") LocalDateTime now,
        @Param("data") IptvSyncLogDO data, @Param("changed") boolean changed);

    int finish(@Param("claim") IptvExecution claim, @Param("now") LocalDateTime now,
        @Param("ended") LocalDateTime ended, @Param("status") String status, @Param("error") String error,
        @Param("data") IptvSyncLogDO data);

    int recover(@Param("now") LocalDateTime now, @Param("ended") LocalDateTime ended);
}
