package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;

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
    int createDraft(@Param("id") String id, @Param("owner") String owner, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_orchestration
        SET draft_revision=draft_revision+1, published_revision_id=#{releaseId}, state='ACTIVE',
            version=version+1, update_time=#{now}
        WHERE orchestration_id=#{id} AND owner_type='USER' AND owner_id=#{owner}
          AND draft_revision=#{expected} AND state IN ('DRAFT','ACTIVE')
        """)
    int publish(@Param("id") String id, @Param("owner") String owner, @Param("expected") int expected,
        @Param("releaseId") String releaseId, @Param("now") LocalDateTime now);

    @Insert("""
        INSERT INTO tb_vision_orchestration(orchestration_id,owner_type,owner_id,name,draft_revision,
            published_revision_id,state,create_time,update_time)
        VALUES (#{id},'SITE_TEMPLATE','1',#{name},1,#{releaseId},'ACTIVE',#{now},#{now})
        """)
    int publishCopy(@Param("id") String id, @Param("name") String name, @Param("releaseId") String releaseId,
        @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_orchestration SET draft_revision=draft_revision+1, published_revision_id=#{releaseId},
            name=#{name},version=version+1,update_time=#{now}
        WHERE orchestration_id=#{id} AND owner_id='1' AND state='ACTIVE'
          AND ((orchestration_id='builtin-person-presence' AND owner_type='USER')
            OR (orchestration_id!='builtin-person-presence' AND owner_type='SITE_TEMPLATE'))
          AND draft_revision=#{expected} AND published_revision_id=#{source}
          AND EXISTS (SELECT 1 FROM tb_vision_orchestration_revision WHERE revision_id=#{source}
            AND orchestration_id=#{id} AND revision_no=#{expected} AND state='PUBLISHED' AND revoked_at IS NULL)
        """)
    int upgrade(@Param("id") String id, @Param("name") String name, @Param("expected") int expected,
        @Param("source") String source, @Param("releaseId") String releaseId, @Param("now") LocalDateTime now);
}
