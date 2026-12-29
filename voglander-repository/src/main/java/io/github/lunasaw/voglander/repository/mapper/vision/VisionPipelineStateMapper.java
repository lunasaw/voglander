package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineStateDO;

@Mapper
public interface VisionPipelineStateMapper extends BaseMapper<VisionPipelineStateDO> {
    @Select("SELECT * FROM tb_vision_pipeline_state WHERE task_id=#{taskId} AND node_id=#{nodeId} "
        + "AND state_key=#{stateKey} LIMIT 1")
    VisionPipelineStateDO selectByIdentity(@Param("taskId") String taskId, @Param("nodeId") String nodeId,
        @Param("stateKey") String stateKey);

    @Update("UPDATE tb_vision_pipeline_state SET value_type=#{valueType}, value_json=#{valueJson}, "
        + "value_sha256=#{valueSha256}, last_observed_at=#{lastObservedAt}, last_transition_at=#{lastTransitionAt}, "
        + "last_event_id=#{lastEventId}, fencing_token=#{fencingToken}, version=version+1, update_time=#{updateTime} "
        + "WHERE state_id=#{stateId} AND version=#{version} AND fencing_token <= #{fencingToken}")
    int updateCas(VisionPipelineStateDO state);

    @Update("UPDATE tb_vision_pipeline_state SET last_observed_at=#{observedAt}, update_time=#{observedAt}, "
        + "fencing_token=#{fence} WHERE task_id=#{taskId} AND node_id=#{nodeId} AND state_key=#{stateKey} "
        + "AND version=#{version} AND fencing_token <= #{fence}")
    int touchCas(@Param("taskId") String taskId, @Param("nodeId") String nodeId,
        @Param("stateKey") String stateKey, @Param("version") long version,
        @Param("fence") long fence, @Param("observedAt") LocalDateTime observedAt);
}
