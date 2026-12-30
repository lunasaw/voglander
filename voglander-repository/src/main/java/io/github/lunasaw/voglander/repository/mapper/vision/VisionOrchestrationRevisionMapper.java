package io.github.lunasaw.voglander.repository.mapper.vision;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionOrchestrationRevisionDO;

@Mapper
public interface VisionOrchestrationRevisionMapper extends BaseMapper<VisionOrchestrationRevisionDO> {
    record Snapshot(String owner, String templateId, String releaseId, int revision,
                    String graph, String graphSha, String plan, String planSha) { }

    // Runtime audit dates are ISO text on PostgreSQL. Resolve ownership and revocation in
    // the same read as the immutable plan without asking JDBC to convert those audit fields.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT o.owner_id,v.orchestration_id,v.revision_id,v.revision_no,
               v.graph_json,v.graph_sha256,v.compiled_plan_json,v.plan_sha256
        FROM tb_vision_orchestration_revision v
        JOIN tb_vision_orchestration o ON o.orchestration_id=v.orchestration_id
        WHERE v.revision_id=#{id} AND v.state='PUBLISHED' AND v.revoked_at IS NULL AND o.state='ACTIVE'
          AND ((o.owner_type='USER' AND o.orchestration_id!='builtin-person-presence') OR (
        """ + VisionTemplateMapper.MANAGED + "))")
    Snapshot published(@Param("id") String id);
}
