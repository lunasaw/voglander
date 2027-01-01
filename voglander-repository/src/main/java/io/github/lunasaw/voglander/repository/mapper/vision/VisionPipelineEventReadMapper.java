package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Only committed changes have both a transition and a matching event for the pipeline execution. */
@Mapper
public interface VisionPipelineEventReadMapper {
    record Row(String taskId, String eventId, String transitionKey, String payload, String digest, long attempt,
               String requestAsset, String requestStatus, String assetStatus, String policy, LocalDateTime expiresAt) {}

    String CHANGES = """
        FROM tb_vision_plugin_event e
        JOIN tb_vision_pipeline_transition t ON t.task_id=e.task_id AND t.event_id=e.event_id
          AND t.fencing_token=e.accepted_attempt
        JOIN tb_biz_task_execution x ON x.execution_id=e.execution_id AND x.task_id=e.task_id
        JOIN tb_biz_task b ON b.task_id=e.task_id AND b.task_type='VISION_PIPELINE'
          AND (b.biz_key IS NULL OR b.biz_key!='VISION_PLUGIN_FLOW')
        JOIN tb_vision_pipeline_task p ON p.task_id=b.task_id
        """;
    String SCOPE = " WHERE e.site_key=#{site} AND e.task_id=#{taskId} ";

    @Select("SELECT COUNT(*) " + CHANGES + SCOPE)
    long count(@Param("site") String site, @Param("taskId") String taskId);

    String EVIDENCE = """
        SELECT e.task_id, e.event_id, t.transition_key, e.canonical_payload, e.payload_sha256,
               e.accepted_attempt, r.asset_id, r.status AS request_status, a.status AS asset_status,
               a.retention_policy, a.expires_at
        """ + CHANGES + """
        LEFT JOIN tb_vision_asset_retention_request r ON r.request_id =
          <choose>
            <when test="_databaseId == 'mysql'">CONCAT('vr_', e.event_id)</when>
            <otherwise>('vr_' || e.event_id)</otherwise>
          </choose>
          AND r.task_id=e.task_id AND r.event_id=e.event_id AND r.fencing_token=e.accepted_attempt
          AND r.requested_policy='EVENT_EVIDENCE'
        LEFT JOIN tb_image_asset a ON a.asset_id=r.asset_id AND a.owner_id=e.task_id AND a.owner_type='VISION_PIPELINE'
          AND EXISTS (SELECT 1 FROM tb_image_asset_source s WHERE s.asset_id=a.asset_id
            AND s.source_type='VISION_FRAME' AND s.source_task_id=e.task_id)
        """;

    // created_at is observedAt written as UTC LocalDateTime by JdbcVisionPipelineStatePort.
    // Compare milliseconds, including whole minutes/seconds, before using the public ID as a tie-break.
    @Select("<script>" + EVIDENCE + SCOPE + """
          <if test="eventId != null">AND e.event_id=#{eventId}</if>
        ORDER BY SUBSTR(REPLACE(t.created_at, ' ', 'T'),1,16) DESC,
                 COALESCE(NULLIF(SUBSTR(t.created_at,18,2),''),'00') DESC,
                 COALESCE(NULLIF(SUBSTR(t.created_at,21,3),''),'000') DESC, e.event_id DESC
        LIMIT #{limit} OFFSET #{offset}
        </script>
        """)
    List<Row> changes(@Param("site") String site, @Param("taskId") String taskId, @Param("eventId") String eventId,
                      @Param("offset") long offset, @Param("limit") int limit);

    // One query per reviewer page. A resumed execution may have inherited a change from an earlier one.
    @Select("<script>" + EVIDENCE + """
        JOIN tb_vision_pipeline_state s ON s.task_id=e.task_id AND s.last_event_id=e.event_id
          AND s.node_id='publishEvent' AND s.state_key='personPresence'
        WHERE e.site_key=#{site} AND e.task_id IN
        <foreach collection="taskIds" item="task" open="(" close=")" separator=",">#{task}</foreach>
        </script>
        """)
    List<Row> latest(@Param("site") String site, @Param("taskIds") List<String> taskIds);
}
