package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

import io.github.lunasaw.voglander.repository.entity.ImageAssetDO;
import io.github.lunasaw.voglander.repository.entity.vision.VisionAssetRetentionRequestDO;

@Mapper
public interface VisionAssetRetentionRequestMapper extends BaseMapper<VisionAssetRetentionRequestDO> {
    record DueRequest(String requestId, int version, int attemptCount, boolean graceExpired) {}

    record FrameWindow(String provider, String node, String bucket, LocalDateTime now,
                       LocalDateTime retryBefore, LocalDateTime staleBefore) {}

    List<DueRequest> selectDue(@Param("now") String now, @Param("staleBefore") String staleBefore,
        @Param("limit") int limit);

    int claimRequest(@Param("id") String id, @Param("version") int version, @Param("now") String now);

    int promoteEvidence(@Param("id") String id, @Param("now") LocalDateTime now);

    int completeRequest(@Param("id") String id, @Param("version") int version, @Param("now") String now);

    int failRequest(@Param("id") String id, @Param("version") int version, @Param("status") String status,
        @Param("retryAt") String retryAt, @Param("now") String now);

    List<ImageAssetDO> selectExpired(@Param("window") FrameWindow window, @Param("limit") int limit);

    int claimExpired(@Param("window") FrameWindow window, @Param("assetId") String assetId,
        @Param("version") int version, @Param("ownerId") String ownerId, @Param("storageKey") String storageKey);
}
