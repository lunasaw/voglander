package io.github.lunasaw.voglander.repository.mapper.vision;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Count and page the same authorized tasks. Expand all their ordered tags only after LIMIT. */
@Mapper
public interface VisionTaskLabelMapper {
    record Filter(String taskId, String releaseId, String groupName, String tag) { }

    record Row(String taskId, String ownerId, String releaseId, String deviceId, String channelId,
               String deviceName, String channelName, String state, String executionState, String health,
               boolean canUse, boolean canReview, LocalDateTime observedAt, String presence,
               String templateId, String graphJson, int revision, String groupName, int labelVersion, String tag) { }

    String FILTERED = VisionTemplateTaskMapper.GRANTED + """
        LEFT JOIN tb_vision_pipeline_task_label l ON l.task_id=p.task_id
        """ + VisionTemplateTaskMapper.VISIBLE + """
        <if test="filter.taskId != null">AND p.task_id=#{filter.taskId}</if>
        <if test="filter.releaseId != null">AND p.release_id=#{filter.releaseId}</if>
        <if test="filter.groupName != null">
          <choose>
            <when test="filter.groupName.isEmpty()">AND (l.task_id IS NULL OR l.group_name='')</when>
            <otherwise>AND l.group_name=#{filter.groupName}</otherwise>
          </choose>
        </if>
        <if test="filter.tag != null">
          AND EXISTS (SELECT 1 FROM tb_vision_pipeline_task_tag f WHERE f.tag=#{filter.tag} AND f.task_id=p.task_id)
        </if>
        """;

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("<script>SELECT COUNT(*) " + FILTERED + "</script>")
    long count(@Param("actor") long actor, @Param("owner") String owner, @Param("use") int use,
               @Param("filter") Filter filter);

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        <script>
        SELECT q.task_id,q.owner_id,q.release_id,q.device_id,q.channel_id,q.device_name_snapshot,q.channel_name_snapshot,
          q.state,x.state AS execution_state,q.runtime_health,q.can_use,q.can_review,
          <choose>
            <when test="_databaseId == 'postgresql'">CAST(s.last_observed_at AS TIMESTAMP)</when>
            <otherwise>s.last_observed_at</otherwise>
          </choose>,
          s.value_json,q.orchestration_id,q.graph_json,q.revision_no,q.group_name,q.label_version,a.tag
        FROM (
          SELECT p.task_id,t.owner_id,p.release_id,p.device_id,p.channel_id,p.device_name_snapshot,p.channel_name_snapshot,
            t.state,t.schedule_version,t.create_time,p.runtime_health,p.orchestration_id,v.graph_json,v.revision_no,
            CASE WHEN u.id=1 THEN 1 ELSE COALESCE(g.can_use,0) END AS can_use,
            CASE WHEN u.id=1 THEN 1 ELSE COALESCE(g.can_review,0) END AS can_review,
            COALESCE(l.group_name,'') AS group_name,COALESCE(l.label_version,0) AS label_version
        """ + FILTERED + """
          ORDER BY t.create_time DESC,t.task_id DESC LIMIT #{limit} OFFSET #{offset}
        ) q
        LEFT JOIN tb_biz_task_execution x ON x.task_id=q.task_id AND x.schedule_version=q.schedule_version
        LEFT JOIN tb_vision_pipeline_state s ON s.task_id=q.task_id AND s.node_id='publishEvent'
          AND s.state_key='personPresence'
        LEFT JOIN tb_vision_pipeline_task_tag a ON a.task_id=q.task_id
        ORDER BY q.create_time DESC,q.task_id DESC,a.tag_order
        </script>
        """)
    List<Row> page(@Param("actor") long actor, @Param("owner") String owner, @Param("use") int use,
                   @Param("filter") Filter filter, @Param("offset") long offset, @Param("limit") int limit);

    // The template writer lock serializes two first writes, including when there is no label row to lock.
    @Insert("""
        INSERT INTO tb_vision_pipeline_task_label(task_id,group_name,label_version)
        SELECT p.task_id,#{group},1 FROM tb_vision_pipeline_task p
        LEFT JOIN tb_vision_pipeline_task_label l ON l.task_id=p.task_id
        WHERE p.task_id=#{taskId} AND l.task_id IS NULL
        """)
    int insertFirst(@Param("taskId") String taskId, @Param("group") String group);

    @Update("""
        UPDATE tb_vision_pipeline_task_label SET group_name=#{group},label_version=label_version+1
        WHERE task_id=#{taskId} AND label_version=#{expected}
        """)
    int replaceGroup(@Param("taskId") String taskId, @Param("expected") int expected, @Param("group") String group);

    @Delete("DELETE FROM tb_vision_pipeline_task_tag WHERE task_id=#{taskId}")
    int deleteTags(@Param("taskId") String taskId);

    @Insert("""
        <script>
        INSERT INTO tb_vision_pipeline_task_tag(task_id,tag_order,tag) VALUES
        <foreach collection="tags" item="tag" index="position" separator=",">
          (#{taskId},#{position},#{tag})
        </foreach>
        </script>
        """)
    int insertTags(@Param("taskId") String taskId, @Param("tags") List<String> tags);
}
