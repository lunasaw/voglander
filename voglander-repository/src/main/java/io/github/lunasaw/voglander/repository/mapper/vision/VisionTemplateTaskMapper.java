package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Grant filtering precedes both pagination and counting, including for stopped tasks. */
@Mapper
public interface VisionTemplateTaskMapper {
    String BINDING = """
        FROM tb_vision_pipeline_task p JOIN tb_biz_task t ON t.task_id=p.task_id
          AND t.task_type='VISION_PIPELINE' AND t.biz_key='VISION_PERSON_TEMPLATE'
          AND t.task_mode='ONCE' AND t.subject_type='CAMERA' AND t.subject_id=p.channel_id
          AND t.owner_type='USER'
        """;
    String TASK = BINDING + VisionTemplateMapper.TASK_RELEASE;
    String GRANTED = TASK + """
        LEFT JOIN tb_vision_template_grant g ON g.release_id=p.release_id AND g.device_id=p.device_id
          AND g.channel_id=p.channel_id AND g.user_id=#{actor}
        JOIN tb_user u ON u.id=#{actor} AND u.status=1
        """;
    String VISIBLE = """
        WHERE (u.id=1 OR g.can_review=1 OR (#{use}=1 AND t.owner_id=#{owner} AND g.can_use=1))
        """;

    @Select("SELECT COUNT(*) " + GRANTED + " WHERE p.task_id=#{task} AND (u.id=1 OR g.can_review=1)")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    int canReview(@Param("actor") long actor, @Param("task") String task);

    record Identity(String taskId, String ownerId, String releaseId, String deviceId, String channelId, int version) { }
    String IDENTITY_FIELDS = "SELECT p.task_id,t.owner_id,p.release_id,p.device_id,p.channel_id,t.version ";
    String IDENTITY = IDENTITY_FIELDS + TASK;

    @Select(IDENTITY + " WHERE p.task_id=#{task}")
    Identity byId(@Param("task") String task);

    // A revoked release still owns its accepted request keys. The caller checks live use rights
    // on the requested release before comparing this immutable binding for an idempotency conflict.
    @Select(IDENTITY_FIELDS + BINDING + """
        JOIN tb_vision_template_request r ON r.task_id=t.task_id
        JOIN tb_vision_orchestration_revision v ON v.revision_id=p.release_id AND v.orchestration_id=p.orchestration_id
        JOIN tb_vision_orchestration o ON o.orchestration_id=v.orchestration_id AND
        """ + VisionTemplateMapper.MANAGED + """
        WHERE r.user_id=#{actor} AND r.request_digest=#{digest}
        """)
    Identity replay(@Param("actor") long actor, @Param("digest") String digest);

    @Select(IDENTITY + """
        WHERE p.release_id=#{release} AND p.device_id=#{device} AND p.channel_id=#{channel}
          AND t.state IN ('SCHEDULED','RUNNING','PAUSED','CANCELLING')
        """)
    Identity active(@Param("release") String release, @Param("device") String device,
        @Param("channel") String channel);

    @Insert("""
        INSERT INTO tb_vision_template_request(user_id,request_digest,task_id) VALUES(#{actor},#{digest},#{task})
        """)
    int remember(@Param("actor") long actor, @Param("digest") String digest, @Param("task") String task);

    // A rapid revoke/restore cannot hand execution rights back to an in-flight frame.
    @Update("""
        UPDATE tb_vision_pipeline_task SET runtime_health='BLOCKED',blocked_reason='VISION_TEMPLATE_REVOKED',
          last_error_code='VISION_TASK_BLOCKED',version=version+1
        WHERE release_id=#{release} AND device_id=#{device} AND channel_id=#{channel}
          AND task_id IN (SELECT task_id FROM tb_biz_task WHERE task_type='VISION_PIPELINE'
            AND biz_key='VISION_PERSON_TEMPLATE' AND owner_type='USER' AND owner_id=#{owner}
            AND state IN ('RUNNING','PAUSED'))
        """)
    int revoke(@Param("release") String release, @Param("device") String device,
        @Param("channel") String channel, @Param("owner") String owner);

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT COUNT(*) " + GRANTED + VISIBLE)
    long count(@Param("actor") long actor, @Param("owner") String owner, @Param("use") int use);

    record Summary(String taskId, String ownerId, String releaseId, String deviceId, String channelId,
                   String deviceName, String channelName, String state, String executionState, String health,
                   boolean canUse, boolean canReview, LocalDateTime observedAt, String presence,
                   String templateId, String graphJson, int revision) { }

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        <script>
        SELECT p.task_id,t.owner_id,p.release_id,p.device_id,p.channel_id,
          p.device_name_snapshot,p.channel_name_snapshot,t.state,x.state AS execution_state,p.runtime_health,
          CASE WHEN u.id=1 THEN 1 ELSE g.can_use END AS can_use,
          CASE WHEN u.id=1 THEN 1 ELSE g.can_review END AS can_review,
          <choose>
            <when test="_databaseId == 'postgresql'">CAST(s.last_observed_at AS TIMESTAMP) AS last_observed_at</when>
            <otherwise>s.last_observed_at</otherwise>
          </choose>,
          s.value_json,p.orchestration_id,v.graph_json,v.revision_no
        """ + GRANTED + """
        LEFT JOIN tb_biz_task_execution x ON x.task_id=t.task_id AND x.schedule_version=t.schedule_version
        LEFT JOIN tb_vision_pipeline_state s ON s.task_id=p.task_id AND s.node_id='publishEvent'
          AND s.state_key='personPresence'
        """ + VISIBLE + " ORDER BY t.create_time DESC,t.task_id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<Summary> page(@Param("actor") long actor, @Param("owner") String owner, @Param("use") int use,
        @Param("offset") long offset, @Param("limit") int limit);
}
