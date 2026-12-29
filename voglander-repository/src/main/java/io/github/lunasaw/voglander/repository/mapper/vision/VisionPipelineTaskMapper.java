package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineTaskDO;

@Mapper
public interface VisionPipelineTaskMapper extends BaseMapper<VisionPipelineTaskDO> {
    @Update("UPDATE tb_vision_pipeline_task SET latest_asset_id=#{assetId}, latest_frame_at=#{frameAt}, "
        + "last_frame_seq=#{frameSeq}, runtime_health=#{health}, consecutive_invalid_frames=#{invalidFrames}, "
        + "last_error_code=#{errorCode}, version=version+1, update_time=#{updateTime} "
        + "WHERE task_id=#{taskId} AND fencing_token=#{fencingToken} AND version=#{version}")
    int updateRuntimeCas(@Param("taskId") String taskId, @Param("assetId") String assetId,
        @Param("frameAt") LocalDateTime frameAt, @Param("frameSeq") long frameSeq, @Param("health") String health,
        @Param("invalidFrames") int invalidFrames, @Param("errorCode") String errorCode,
        @Param("fencingToken") long fencingToken, @Param("version") int version,
        @Param("updateTime") LocalDateTime updateTime);
}
