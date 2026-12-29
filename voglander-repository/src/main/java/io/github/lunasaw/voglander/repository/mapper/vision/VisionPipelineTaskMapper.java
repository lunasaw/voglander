package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineTaskDO;

@Mapper
public interface VisionPipelineTaskMapper extends BaseMapper<VisionPipelineTaskDO> {
    String OWNED = """
         AND EXISTS (
            SELECT 1 FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
            WHERE e.execution_id=#{executionId} AND e.task_id=#{taskId}
              AND e.state='RUNNING' AND e.claim_token=#{claimToken} AND e.lease_until > #{now}
              AND e.attempt_count=#{attempt} AND e.schedule_version=#{generation}
              AND t.schedule_version=e.schedule_version AND t.state IN ('RUNNING','PAUSED')
              AND t.task_type='VISION_PIPELINE' AND t.task_mode='ONCE')
        """;

    // A continuous task has exactly one execution. Its claim CAS increments attempt_count.
    @Update("""
        UPDATE tb_vision_pipeline_task SET fencing_token=#{attempt}, version=version+1, update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token < #{attempt}
        """ + OWNED)
    int acquire(@Param("taskId") String taskId, @Param("executionId") String executionId,
        @Param("claimToken") String claimToken, @Param("attempt") int attempt,
        @Param("generation") long generation, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_pipeline_task SET version=version+1, update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token=#{attempt}
        """ + OWNED)
    int lockOwned(@Param("taskId") String taskId, @Param("executionId") String executionId,
        @Param("claimToken") String claimToken, @Param("attempt") int attempt,
        @Param("generation") long generation, @Param("now") LocalDateTime now);

    @Select("SELECT owner_id FROM tb_biz_task WHERE task_id=#{taskId} AND owner_type='USER' AND task_type='VISION_PIPELINE'")
    String owner(@Param("taskId") String taskId);

    String READY_ASSET = """
          AND EXISTS (SELECT 1 FROM tb_image_asset a JOIN tb_image_asset_source s ON s.asset_id=a.asset_id
            WHERE a.asset_id=#{assetId} AND a.owner_type='VISION_PIPELINE' AND a.owner_id=#{taskId}
              AND a.status='AVAILABLE' AND (a.expires_at IS NULL OR a.expires_at > #{now})
              AND s.source_type='VISION_FRAME' AND s.source_task_id=#{taskId} AND s.source_entity_id=#{frameId})
        """;

    @Select("""
        SELECT COUNT(*) FROM tb_vision_pipeline_task
        WHERE task_id=#{taskId} AND latest_asset_id=#{assetId}
        """ + READY_ASSET)
    int canRecover(@Param("taskId") String taskId, @Param("frameId") String frameId,
        @Param("assetId") String assetId, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_pipeline_task SET latest_asset_id=#{assetId}, latest_frame_at=#{now}, update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token=#{fence}
        """ + READY_ASSET)
    int updateLatest(@Param("taskId") String taskId, @Param("fence") long fence,
        @Param("frameId") String frameId, @Param("assetId") String assetId, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_pipeline_task SET runtime_health=#{health}, last_error_code=#{error},
          last_frame_seq=last_frame_seq+1, consecutive_invalid_frames=CASE WHEN #{healthy} = 1
          THEN 0 ELSE consecutive_invalid_frames+1 END, last_invalid_at=CASE WHEN #{healthy} = 1
          THEN last_invalid_at ELSE #{now} END, blocked_reason=#{blocked}, update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token=#{fence}
        """)
    int finish(@Param("taskId") String taskId, @Param("fence") long fence, @Param("health") String health,
        @Param("error") String error, @Param("healthy") int healthy, @Param("blocked") String blocked,
        @Param("now") LocalDateTime now);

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
