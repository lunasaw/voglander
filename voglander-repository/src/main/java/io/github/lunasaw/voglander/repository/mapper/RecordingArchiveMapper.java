package io.github.lunasaw.voglander.repository.mapper;

import java.util.List;
import io.github.lunasaw.voglander.repository.entity.RecordingArchiveDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface RecordingArchiveMapper {
    int record(@Param("s") RecordingArchiveDO segment);

    int markScan(@Param("scan") String scan, @Param("completed") int completed);

    Integer completed(@Param("scan") String scan);

    int markMissing(@Param("node") String node, @Param("device") String device,
        @Param("channel") String channel, @Param("from") long from, @Param("to") long to);

    RecordingArchiveDO find(@Param("key") String key);

    List<RecordingArchiveDO> search(@Param("nodes") List<String> nodes, @Param("device") String device,
        @Param("channel") String channel, @Param("from") long from, @Param("to") long to,
        @Param("start") Long start, @Param("cursorNode") String cursorNode, @Param("key") String key, @Param("limit") int limit);

    List<RecordingArchiveDO> page(@Param("node") String node, @Param("after") String after, @Param("limit") int limit);

    int protect(@Param("key") String key, @Param("until") long until);

    Integer readers(@Param("key") String key);

    int beginRead(@Param("key") String key, @Param("now") long now);

    int endRead(@Param("key") String key);

    int claimDeletion(@Param("key") String key, @Param("now") long now);

    int finishDeletion(@Param("key") String key, @Param("next") String next);
}
