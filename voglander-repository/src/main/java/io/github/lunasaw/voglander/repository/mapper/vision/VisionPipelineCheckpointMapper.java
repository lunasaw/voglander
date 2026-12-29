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

    @Update("""
        UPDATE tb_vision_pipeline_checkpoint SET checkpoint_status=#{status}, version=version+1,
            fencing_token=#{fence}, update_time=#{now}
        WHERE task_id=#{taskId} AND frame_id=#{frameId} AND fencing_token <= #{fence}
        """)
    int finish(@Param("taskId") String taskId, @Param("frameId") String frameId, @Param("fence") long fence,
        @Param("status") String status, @Param("now") java.time.LocalDateTime now);
}
