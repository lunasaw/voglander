package io.github.lunasaw.voglander.repository.mapper.vision;

import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Live assignment reads deliberately bypass session and device caches. */
@Mapper
public interface VisionTemplateMapper {
    // Only the original USER root is a template. Copies are explicit site-owned roots.
    String OFFICIAL = "builtin-person-presence";
    String MANAGED = """
        o.owner_id='1' AND ((o.orchestration_id='builtin-person-presence' AND o.owner_type='USER')
          OR (o.orchestration_id!='builtin-person-presence' AND o.owner_type='SITE_TEMPLATE'))
        """;
    String ROOT = """
        JOIN tb_vision_orchestration o ON o.orchestration_id=v.orchestration_id
          AND o.state='ACTIVE' AND v.state='PUBLISHED' AND v.revoked_at IS NULL AND
        """ + MANAGED;
    String RELEASE = " FROM tb_vision_orchestration_revision v " + ROOT;
    String TASK_RELEASE = """
        JOIN tb_vision_orchestration_revision v ON v.revision_id=p.release_id
          AND v.orchestration_id=p.orchestration_id
        """ + ROOT;

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT v.revision_id" + RELEASE
        + " WHERE o.orchestration_id='builtin-person-presence' AND v.revision_id=o.published_revision_id")
    String published();

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT COUNT(*) FROM tb_vision_orchestration WHERE orchestration_id=#{id} AND owner_type='SITE_TEMPLATE'")
    int siteTemplate(@Param("id") String id);

    default boolean managed(String id) {
        return OFFICIAL.equals(id) || siteTemplate(id) == 1;
    }

    record Version(String templateId, int revision, boolean current) { }

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT o.orchestration_id,v.revision_no,CASE WHEN v.revision_id=o.published_revision_id THEN 1 ELSE 0 END"
        + RELEASE + " WHERE v.revision_id=#{release}")
    Version version(@Param("release") String release);

    record Entry(String templateId, String releaseId, int revision, boolean current,
                 boolean canUse, boolean canReview, String graphJson) { }

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT o.orchestration_id,v.revision_id,v.revision_no,
          CASE WHEN v.revision_id=o.published_revision_id THEN 1 ELSE 0 END AS is_current,
          COALESCE(g.can_use,0) AS can_use,COALESCE(g.can_review,0) AS can_review,v.graph_json
        """ + RELEASE + """
        JOIN tb_user u ON u.id=#{actor} AND u.status=1
        LEFT JOIN (SELECT release_id,MAX(can_use) AS can_use,MAX(can_review) AS can_review
            FROM tb_vision_template_grant WHERE user_id=#{actor} GROUP BY release_id) g ON g.release_id=v.revision_id
        WHERE u.id=1 OR g.can_use=1 OR g.can_review=1
        ORDER BY CASE WHEN o.orchestration_id='builtin-person-presence' THEN 0 ELSE 1 END,
          o.orchestration_id,v.revision_no DESC
        """)
    List<Entry> catalog(@Param("actor") long actor);

    // There is no template row to lock on first publication. Lock the fixed owner on row-locking engines.
    // SQLite must leave its first table access to the write below to avoid upgrading a read transaction.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        <script>
        SELECT 1
        <if test="_databaseId == 'mysql' or _databaseId == 'postgresql'">
            FROM tb_user WHERE id=1 FOR UPDATE
        </if>
        </script>
        """)
    Integer lockPublisher();

    // SQLite needs a write reservation before its first read, even when the table is empty.
    // No row (including the root version) changes on a replay.
    @Update("UPDATE tb_vision_orchestration SET version=version WHERE 1=0")
    int reserveWriter();

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        <script>
        SELECT 1 FROM tb_vision_orchestration
        WHERE orchestration_id='builtin-person-presence' AND owner_type='USER' AND owner_id='1'
        <if test="_databaseId == 'mysql' or _databaseId == 'postgresql'">FOR UPDATE</if>
        </script>
        """)
    Integer lockTemplate();

    @Select("SELECT COUNT(*) FROM tb_user WHERE id=#{actor} AND status=1")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    int enabled(@Param("actor") long actor);

    record Assignment(long userId, String deviceId, String channelId, boolean canUse, boolean canReview) { }

    @Select("""
        SELECT user_id,device_id,channel_id,can_use,can_review FROM tb_vision_template_grant
        WHERE release_id=#{release} ORDER BY user_id,device_id,channel_id
        """)
    List<Assignment> grants(@Param("release") String release);

    String REMOVE = """
        DELETE FROM tb_vision_template_grant
        WHERE release_id=#{release} AND user_id=#{grant.userId}
          AND device_id=#{grant.deviceId} AND channel_id=#{grant.channelId}
        """;

    // Check the persisted assignment itself: an administrator may revoke an already disabled user's access.
    @Delete(REMOVE + " AND can_use=1")
    int removeUse(@Param("release") String release, @Param("grant") Assignment grant);

    @Delete(REMOVE)
    int remove(@Param("release") String release, @Param("grant") Assignment grant);

    @Insert("""
        INSERT INTO tb_vision_template_grant(release_id,user_id,device_id,channel_id,grant_id,can_use,can_review)
        VALUES (#{release},#{grant.userId},#{grant.deviceId},#{grant.channelId},#{grantId},#{use},#{review})
        """)
    int add(@Param("release") String release, @Param("grant") Assignment grant,
        @Param("grantId") String grantId, @Param("use") int use, @Param("review") int review);

    record Camera(String deviceId, String channelId, String deviceName, String channelName, boolean online) { }

    String CAMERA = """
        SELECT d.device_id,c.channel_id,d.name AS device_name,c.name AS channel_name,
            CASE WHEN d.status=1 AND c.status=1 THEN 1 ELSE 0 END AS online
        FROM tb_device d JOIN tb_device_channel c ON c.device_id=d.device_id
        """;

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select(CAMERA + " WHERE d.device_id=#{device} AND c.channel_id=#{channel}")
    Camera camera(@Param("device") String device, @Param("channel") String channel);

    @Select(CAMERA + """
        WHERE #{actor}=1 OR EXISTS (
            SELECT 1 FROM tb_vision_template_grant g WHERE g.device_id=c.device_id AND g.channel_id=c.channel_id
              AND g.release_id=#{release} AND g.user_id=#{actor} AND g.can_use=1)
        ORDER BY d.device_id,c.channel_id
        """)
    List<Camera> cameras(@Param("actor") long actor, @Param("release") String release);

    record Rights(int canUse, int canReview) { }

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT COALESCE(MAX(can_use),0) AS can_use,COALESCE(MAX(can_review),0) AS can_review
        FROM tb_vision_template_grant WHERE user_id=#{actor} AND release_id=#{release}
        """)
    Rights rights(@Param("actor") long actor, @Param("release") String release);

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT g.grant_id FROM tb_vision_template_grant g JOIN tb_user u ON u.id=g.user_id AND u.status=1
        WHERE g.user_id=#{actor} AND g.release_id=#{release} AND g.device_id=#{device}
          AND g.channel_id=#{channel} AND g.can_use=1 AND EXISTS (SELECT 1
        """ + RELEASE + " WHERE v.revision_id=g.release_id)")
    String assignedUseGrant(@Param("actor") long actor, @Param("release") String release, @Param("device") String device,
        @Param("channel") String channel);

    // Existing tasks keep their published release. Selection of a new task additionally requires the current version.
    default String useGrant(long actor, String release, String device, String channel) {
        if (actor != 1) return assignedUseGrant(actor, release, device, channel);
        return enabled(actor) == 1 && release != null && version(release) != null ? release : null;
    }
}
