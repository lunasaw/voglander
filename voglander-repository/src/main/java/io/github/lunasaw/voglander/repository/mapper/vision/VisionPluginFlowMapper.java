package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Private reads join the accepted task, exact revision and camera. Never expose a task payload as a response. */
@Mapper
public interface VisionPluginFlowMapper {
    String ROOT = """
        JOIN tb_vision_orchestration o ON o.orchestration_id=v.orchestration_id AND o.state='ACTIVE'
          AND v.state='PUBLISHED' AND v.revoked_at IS NULL
        """;
    String DESIGNER = """
        o.owner_type='VISION_PLUGIN_FLOW' AND o.owner_id='1'
        AND o.published_revision_id=v.revision_id AND v.revision_no=1
        """;
    String FROM = """
        FROM tb_biz_task t JOIN tb_vision_pipeline_task p ON p.task_id=t.task_id
          AND t.task_type='VISION_PIPELINE' AND t.task_mode='ONCE' AND t.owner_type='USER'
          AND t.subject_type='CAMERA' AND t.subject_id=p.channel_id AND p.source_mode='DEVICE_CHANNEL'
        JOIN tb_vision_orchestration_revision v ON v.revision_id=p.release_id
          AND v.orchestration_id=p.orchestration_id AND v.graph_sha256=p.release_sha256
          AND v.plan_sha256=p.plan_sha256
        """ + ROOT;
    String ACCESS = """
        JOIN tb_user u ON u.id=1 AND u.status=1
        JOIN tb_device d ON d.device_id=p.device_id AND d.status=1
        JOIN tb_device_channel c ON c.device_id=d.device_id AND c.channel_id=p.channel_id AND c.status=1
        WHERE t.task_id=#{taskId} AND t.owner_id='1' AND t.biz_key='VISION_PLUGIN_FLOW' AND
        """ + DESIGNER;

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT COUNT(*) FROM tb_user WHERE id=1 AND status=1")
    int administrator();

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select(VisionTemplateMapper.CAMERA + " WHERE d.status=1 AND c.status=1 ORDER BY d.device_id,c.channel_id")
    List<VisionTemplateMapper.Camera> channels();

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT o.owner_id,v.orchestration_id,v.revision_id,v.revision_no,
               v.graph_json,v.graph_sha256,v.compiled_plan_json,v.plan_sha256
        FROM tb_vision_orchestration_revision v
        """ + ROOT + " WHERE v.revision_id=#{release} AND o.owner_id=#{owner} AND " + DESIGNER)
    VisionOrchestrationRevisionMapper.Snapshot published(@Param("owner") String owner, @Param("release") String release);

    record Row(String taskId, String owner, String taskName, String key, String state, int version,
               String orchestration, String release, String graph, String graphSha, String plan, String planSha,
               String device, String channel, String deviceName, String channelName, int interval, int ttl,
               String health, long frames, LocalDateTime lastFrameAt, String payload, long fence) {}

    // Read in bounded batches. The caller filters by exact compiled node identity before pagination.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        <script>
        SELECT t.task_id,t.owner_id,t.task_name,t.biz_key,t.state,t.version,
               p.orchestration_id,p.release_id,
               <choose><when test="taskId != null">v.graph_json,</when><otherwise>NULL AS graph_json,</otherwise></choose>
               p.release_sha256,v.compiled_plan_json,p.plan_sha256,
               p.device_id,p.channel_id,p.device_name_snapshot,p.channel_name_snapshot,p.interval_seconds,p.frame_ttl_seconds,
               p.runtime_health,p.last_frame_seq,
               <choose>
                 <when test="_databaseId == 'postgresql'">CAST(p.latest_frame_at AS TIMESTAMP) AS latest_frame_at,</when>
                 <otherwise>p.latest_frame_at,</otherwise>
               </choose>
               <choose><when test="taskId != null or active">t.payload,</when><otherwise>NULL AS payload,</otherwise></choose>
               p.fencing_token
        """ + FROM + """
        JOIN tb_user u ON u.id=1 AND u.status=1
        WHERE ((t.biz_key='VISION_PLUGIN_FLOW' AND t.owner_id='1' AND
        """ + DESIGNER + ") OR (t.biz_key='VISION_PERSON_TEMPLATE' AND " + VisionTemplateMapper.MANAGED + """
        ))
        <if test="taskId != null"> AND t.task_id=#{taskId} </if>
        <if test="before != null"> AND t.task_id &lt; #{before} </if>
        <if test="active"> AND t.state IN ('SCHEDULED','RUNNING','PAUSED','CANCELLING') </if>
        ORDER BY t.task_id DESC LIMIT #{limit}
        </script>
        """)
    List<Row> rows(@Param("taskId") String taskId, @Param("before") String before,
                   @Param("active") boolean active, @Param("limit") int limit);

    // Fail closed when a running binding cannot be resolved, including orphaned or revoked revisions.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT COUNT(*) FROM tb_biz_task WHERE task_type='VISION_PIPELINE'
          AND state IN ('SCHEDULED','RUNNING','PAUSED','CANCELLING') AND task_mode='ONCE'
        """)
    long activeCount();

    record Execution(String id, int attempt, String state, LocalDateTime started, LocalDateTime finished, String failure) {}

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT e.execution_id,e.attempt_count,e.state,e.started_at,e.finished_at,e.failure_code
        FROM tb_biz_task_execution e JOIN tb_biz_task t ON e.task_id=t.task_id AND t.schedule_version=e.schedule_version
        WHERE e.task_id=#{taskId} AND t.task_type='VISION_PIPELINE' AND t.task_mode='ONCE'
          AND t.biz_key IN ('VISION_PERSON_TEMPLATE','VISION_PLUGIN_FLOW')
        ORDER BY e.create_time DESC,e.execution_id DESC LIMIT 50
        """)
    List<Execution> executions(@Param("taskId") String taskId);

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        <script>
        SELECT COUNT(*) FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
        JOIN tb_vision_pipeline_task p ON p.task_id=e.task_id
        WHERE e.task_id=#{taskId} AND e.execution_id=#{executionId} AND e.state='RUNNING'
          AND t.state='RUNNING' AND t.task_type='VISION_PIPELINE' AND t.biz_key='VISION_PLUGIN_FLOW'
          AND e.attempt_count=#{attempt} AND p.fencing_token=e.attempt_count
          AND t.schedule_version=e.schedule_version AND e.claim_token IS NOT NULL AND e.lease_until > #{now}
        """ + VisionPipelineTaskMapper.SQLITE_LIVE_LEASE + "</script>")
    int live(@Param("taskId") String taskId, @Param("executionId") String executionId,
             @Param("attempt") int attempt, @Param("now") LocalDateTime now);

    // The current lease is already locked. Its recovery path reuses the prior attempt's READY frame.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT COUNT(*) FROM tb_vision_pipeline_checkpoint c
        WHERE c.task_id=#{taskId} AND c.execution_id=#{executionId} AND c.frame_id=#{frameId}
        AND c.fencing_token <= #{attempt} AND c.checkpoint_status='READY'
        AND c.image_asset_id=#{assetId} AND c.input_sha256=#{planSha}
        """)
    int checkpoint(@Param("taskId") String taskId, @Param("executionId") String executionId,
                   @Param("attempt") int attempt, @Param("frameId") String frameId,
                   @Param("assetId") String assetId, @Param("planSha") String planSha);
}
