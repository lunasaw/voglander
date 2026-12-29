package io.github.lunasaw.voglander.repository.mapper.vision;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionOrchestrationDO;

@Mapper
public interface VisionOrchestrationMapper extends BaseMapper<VisionOrchestrationDO> {
    @Insert("""
        INSERT INTO tb_vision_orchestration(orchestration_id, owner_type, owner_id, name,
            draft_revision, state, create_time, update_time)
        SELECT #{id}, 'USER', #{owner}, #{id}, 0, 'DRAFT', #{now}, #{now}
        WHERE NOT EXISTS (SELECT 1 FROM tb_vision_orchestration WHERE orchestration_id=#{id})
        """)
    int createDraft(@Param("id") String id, @Param("owner") String owner, @Param("now") java.time.LocalDateTime now);

    @Update("""
        UPDATE tb_vision_orchestration
        SET draft_revision=draft_revision+1, published_revision_id=#{releaseId}, state='ACTIVE',
            version=version+1, update_time=#{now}
        WHERE orchestration_id=#{id} AND owner_type='USER' AND owner_id=#{owner}
          AND draft_revision=#{expected} AND state IN ('DRAFT','ACTIVE')
        """)
    int publish(@Param("id") String id, @Param("owner") String owner, @Param("expected") int expected,
        @Param("releaseId") String releaseId, @Param("now") java.time.LocalDateTime now);
}
