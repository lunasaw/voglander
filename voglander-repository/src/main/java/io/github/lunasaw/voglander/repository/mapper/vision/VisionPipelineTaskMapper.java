package io.github.lunasaw.voglander.repository.mapper.vision;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.common.constant.vision.VisionPipelinePermissions;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineTaskDO;

@Mapper
public interface VisionPipelineTaskMapper extends BaseMapper<VisionPipelineTaskDO> {
    // The original PostgreSQL runtime schema stores local times as TEXT. Only convert the
    // selected columns, so old bindings remain readable without rewriting any task rows.
    @Override
    @Select("""
        <script>
        SELECT task_id,orchestration_id,release_id,release_sha256,plan_sha256,device_id,channel_id,
          device_name_snapshot,channel_name_snapshot,interval_seconds,frame_ttl_seconds,transition_retention,
          latest_asset_id,last_frame_seq,source_mode,runtime_health,consecutive_invalid_frames,
          last_error_code,blocked_reason,fencing_token,version,
          <choose>
            <when test="_databaseId == 'postgresql'">
              CAST(latest_frame_at AS TIMESTAMP) AS latest_frame_at,
              CAST(last_invalid_at AS TIMESTAMP) AS last_invalid_at,
              CAST(create_time AS TIMESTAMP) AS create_time,
              CAST(update_time AS TIMESTAMP) AS update_time
            </when>
            <otherwise>latest_frame_at,last_invalid_at,create_time,update_time</otherwise>
          </choose>
        FROM tb_vision_pipeline_task WHERE task_id=#{id}
        </script>
        """)
    VisionPipelineTaskDO selectById(@Param("id") Serializable id);

    // SQLite can wait for the writer after MyBatis has bound the Java timestamp. Check its
    // execution-time clock as well. Leases are stored as JVM-local ISO dates, without an offset.
    String SQLITE_LIVE_LEASE = """
        <if test="_databaseId == 'sqlite'">
          <bind name="zoneSeconds" value="@java.time.OffsetDateTime@now().getOffset().getTotalSeconds()"/>
          AND julianday(lease_until) > julianday('now') + #{zoneSeconds} / 86400.0
        </if>
        """;

    String OWNED = """
         AND EXISTS (
            SELECT 1 FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
            WHERE e.execution_id=#{executionId} AND e.task_id=#{taskId}
              AND e.state='RUNNING' AND e.claim_token=#{claimToken} AND e.lease_until > #{now}
        """ + SQLITE_LIVE_LEASE + """
              AND e.attempt_count=#{attempt} AND e.schedule_version=#{generation}
              AND t.schedule_version=e.schedule_version AND t.state IN ('RUNNING','PAUSED')
              AND t.task_type='VISION_PIPELINE' AND t.task_mode='ONCE')
        """;

    // A continuous task has exactly one execution. Its claim CAS increments attempt_count.
    @Update("""
        <script>
        UPDATE tb_vision_pipeline_task SET fencing_token=#{attempt}, version=version+1, update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token &lt; #{attempt}
        """ + OWNED + "</script>")
    int acquire(@Param("taskId") String taskId, @Param("executionId") String executionId,
        @Param("claimToken") String claimToken, @Param("attempt") int attempt,
        @Param("generation") long generation, @Param("now") LocalDateTime now);

    @Update("""
        <script>
        UPDATE tb_vision_pipeline_task SET version=version+1, update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token=#{attempt}
        """ + OWNED + "</script>")
    int lockOwned(@Param("taskId") String taskId, @Param("executionId") String executionId,
        @Param("claimToken") String claimToken, @Param("attempt") int attempt,
        @Param("generation") long generation, @Param("now") LocalDateTime now);

    @Select("SELECT owner_id FROM tb_biz_task WHERE task_id=#{taskId} AND owner_type='USER' AND task_type='VISION_PIPELINE'")
    String owner(@Param("taskId") String taskId);

    @Select("""
        SELECT t.task_id FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
        WHERE e.execution_id=#{executionId} AND e.claim_token=#{token} AND e.state='RUNNING'
          AND e.lease_until > #{now} AND t.task_type='VISION_PIPELINE' AND t.state IN ('RUNNING','PAUSED')
          AND e.schedule_version=t.schedule_version
        """)
    String pipelineForExecution(@Param("executionId") String executionId, @Param("token") String token,
        @Param("now") LocalDateTime now);

    @Update("""
        <script>
        UPDATE tb_biz_task_execution
        SET heartbeat_at=#{now}, lease_until=#{until}, update_time=#{now}, version=version+1
        WHERE execution_id=#{executionId} AND task_id=#{taskId} AND state='RUNNING'
          AND claim_token=#{token} AND lease_until > #{now}
        """ + SQLITE_LIVE_LEASE + """
          AND EXISTS (
            SELECT 1 FROM tb_vision_pipeline_task p JOIN tb_biz_task t ON t.task_id=p.task_id
            WHERE p.task_id=#{taskId} AND p.fencing_token=tb_biz_task_execution.attempt_count
              AND t.schedule_version=tb_biz_task_execution.schedule_version
              AND t.task_type='VISION_PIPELINE' AND t.state IN ('RUNNING','PAUSED'))
        </script>
        """)
    int renew(@Param("taskId") String taskId, @Param("executionId") String executionId,
        @Param("token") String token, @Param("now") LocalDateTime now, @Param("until") LocalDateTime until);

    // Read the live camera and RBAC facts together. Do not trust the session, device cache or a previous frame.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        <script>
        SELECT m.permission
        FROM tb_vision_pipeline_task p
        JOIN tb_biz_task t ON t.task_id=p.task_id AND t.owner_type='USER' AND t.owner_id=#{owner}
        JOIN tb_device d ON d.device_id=p.device_id AND d.status=1
        JOIN tb_device_channel c ON c.device_id=d.device_id AND c.channel_id=p.channel_id AND c.status=1
        JOIN tb_user u ON u.id=#{actor} AND u.status=1
        JOIN tb_user_role ur ON ur.user_id=u.id
        JOIN tb_role r ON r.id=ur.role_id AND r.status=1
        JOIN tb_role_menu rm ON rm.role_id=r.id
        JOIN tb_menu m ON m.id=rm.menu_id AND m.status=1
        WHERE p.task_id=#{taskId} AND t.task_type='VISION_PIPELINE' AND t.task_mode='ONCE'
          AND t.subject_type='CAMERA' AND t.subject_id=p.channel_id
          AND (t.biz_key IS NULL OR t.biz_key!='VISION_PERSON_TEMPLATE' OR (
            COALESCE(p.blocked_reason,'')!='VISION_TEMPLATE_REVOKED'
            AND EXISTS (SELECT 1 FROM tb_vision_template_grant g
              JOIN tb_vision_orchestration_revision v ON v.revision_id=g.release_id
        """ + VisionTemplateMapper.ROOT + """
              WHERE v.orchestration_id=p.orchestration_id AND g.release_id=p.release_id AND g.user_id=u.id AND g.device_id=p.device_id
                AND g.channel_id=p.channel_id AND g.can_use=1)))
          AND m.permission IN
        <foreach collection="required" item="permission" open="(" close=")" separator=",">#{permission}</foreach>
        </script>
        """)
    List<String> livePermissions(@Param("taskId") String taskId, @Param("owner") String owner,
        @Param("actor") long actor, @Param("required") List<String> required);

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT COUNT(*) " + VisionTemplateTaskMapper.TASK + """
        JOIN tb_user u ON u.id=1 AND u.status=1
        JOIN tb_device d ON d.device_id=p.device_id AND d.status=1
        JOIN tb_device_channel c ON c.device_id=d.device_id AND c.channel_id=p.channel_id AND c.status=1
        WHERE p.task_id=#{taskId} AND t.owner_id='1'
          AND COALESCE(p.blocked_reason,'')!='VISION_TEMPLATE_REVOKED'
        """)
    int activeAdministratorTemplate(@Param("taskId") String taskId);

    // A designer task may never fall back to ordinary per-user grants if its root or camera disappears.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT CASE WHEN biz_key='VISION_PLUGIN_FLOW' THEN 1 ELSE 0 END FROM tb_biz_task WHERE task_id=#{taskId}")
    Integer designer(@Param("taskId") String taskId);

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT COUNT(*) " + VisionPluginFlowMapper.FROM + VisionPluginFlowMapper.ACCESS)
    int activeDesigner(@Param("taskId") String taskId);

    default boolean hasAccess(String taskId) {
        if (Integer.valueOf(1).equals(designer(taskId))) return activeDesigner(taskId) == 1;
        String owner = owner(taskId);
        if ("1".equals(owner) && activeAdministratorTemplate(taskId) == 1) return true;
        // Compare the actual permission strings in Java even when the database collation folds case.
        return owner != null && owner.matches("[1-9][0-9]{0,17}")
            && livePermissions(taskId, owner, Long.parseLong(owner), VisionPipelinePermissions.REQUIRED)
                .containsAll(VisionPipelinePermissions.REQUIRED);
    }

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
        UPDATE tb_vision_pipeline_task SET runtime_health='BLOCKED', last_error_code=#{error},
          blocked_reason=CASE WHEN blocked_reason='VISION_TEMPLATE_REVOKED' THEN blocked_reason ELSE #{error} END,
          update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token=#{fence}
        """)
    int block(@Param("taskId") String taskId, @Param("fence") long fence,
        @Param("error") String error, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE tb_vision_pipeline_task SET runtime_health=#{health}, last_error_code=#{error},
          last_frame_seq=last_frame_seq+1, consecutive_invalid_frames=CASE WHEN #{healthy} = 1
          THEN 0 ELSE consecutive_invalid_frames+1 END, last_invalid_at=CASE WHEN #{healthy} = 1
          THEN last_invalid_at ELSE #{now} END, blocked_reason=NULL, update_time=#{now}
        WHERE task_id=#{taskId} AND fencing_token=#{fence} AND COALESCE(blocked_reason,'')!='VISION_TEMPLATE_REVOKED'
        """)
    int finish(@Param("taskId") String taskId, @Param("fence") long fence, @Param("health") String health,
        @Param("error") String error, @Param("healthy") int healthy,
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
