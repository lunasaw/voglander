package io.github.lunasaw.voglander.repository.mapper.vision;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineCheckpointDO;

@Mapper
public interface VisionPipelineCheckpointMapper extends BaseMapper<VisionPipelineCheckpointDO> {
    @Select("SELECT * FROM tb_vision_pipeline_checkpoint WHERE task_id=#{taskId}")
    VisionPipelineCheckpointDO forTask(@Param("taskId") String taskId);

    /** Called after the claim CAS in the same transaction. Never invalidate a committed frame. */
    @Update("""
        UPDATE tb_vision_pipeline_checkpoint
        SET checkpoint_status=#{terminal}, image_asset_id=NULL, completed_node_id=NULL, input_sha256=NULL,
            version=version+1, fencing_token=#{attempt}, update_time=#{now}
        WHERE task_id=#{taskId} AND execution_id=#{executionId}
          AND checkpoint_status='READY' AND fencing_token <= #{attempt}
        """)
    int retirePending(@Param("taskId") String taskId, @Param("executionId") String executionId,
        @Param("attempt") int attempt, @Param("terminal") String terminal, @Param("now") java.time.LocalDateTime now);

    @Update("""
        UPDATE tb_vision_pipeline_checkpoint SET checkpoint_status=#{status}, version=version+1,
            fencing_token=#{fence}, update_time=#{now}
        WHERE task_id=#{taskId} AND frame_id=#{frameId} AND fencing_token <= #{fence}
        """)
    int finish(@Param("taskId") String taskId, @Param("frameId") String frameId, @Param("fence") long fence,
        @Param("status") String status, @Param("now") java.time.LocalDateTime now);
}
