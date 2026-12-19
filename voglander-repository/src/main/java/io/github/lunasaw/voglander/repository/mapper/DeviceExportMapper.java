package io.github.lunasaw.voglander.repository.mapper;

import java.time.LocalDateTime;
import java.util.List;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.entity.DeviceExportDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Only the primary key cursor and the four explicitly allowed device columns are read. */
@Mapper
public interface DeviceExportMapper extends BaseMapper<DeviceExportDO> {
    Long upperBound();

    List<DeviceDO> readBatch(@Param("after") Long after, @Param("upper") long upper, @Param("limit") int limit);

    int promote(@Param("id") String id, @Param("task") String task, @Param("execution") String execution,
                @Param("attempt") int attempt, @Param("owner") String owner, @Param("now") LocalDateTime now,
                @Param("nowMs") long nowMs);

    int countReady(@Param("id") String id, @Param("task") String task, @Param("execution") String execution,
                   @Param("attempt") int attempt, @Param("owner") String owner);

    int discard(@Param("id") String id, @Param("task") String task, @Param("execution") String execution,
                @Param("attempt") int attempt, @Param("owner") String owner);

    DeviceExportDO download(@Param("id") String id, @Param("task") String task,
                            @Param("execution") String execution, @Param("owner") String owner,
                            @Param("nowMs") long nowMs);

    List<String> expired(@Param("nowMs") long nowMs, @Param("limit") int limit);

    int deleteExpired(@Param("nowMs") long nowMs, @Param("ids") List<String> ids);
}
