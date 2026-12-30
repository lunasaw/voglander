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
    String PUBLISHED = """
        SELECT o.published_revision_id FROM tb_vision_orchestration o
        JOIN tb_vision_orchestration_revision v ON v.revision_id=o.published_revision_id
          AND v.orchestration_id=o.orchestration_id
        WHERE o.orchestration_id='builtin-person-presence' AND o.owner_type='USER' AND o.owner_id='1'
          AND o.state='ACTIVE' AND v.state='PUBLISHED' AND v.revoked_at IS NULL
        """;

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select(PUBLISHED)
    String published();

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

    // Locks the existing template and serializes writers on SQLite even before it exists.
    @Update("""
        UPDATE tb_vision_orchestration SET version=version+1
        WHERE orchestration_id='builtin-person-presence' AND owner_type='USER' AND owner_id='1'
        """)
    int lockTemplate();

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
          AND g.channel_id=#{channel} AND g.can_use=1 AND g.release_id IN (
        """ + PUBLISHED + ")")
    String assignedUseGrant(@Param("actor") long actor, @Param("release") String release, @Param("device") String device,
        @Param("channel") String channel);

    // The current release is the administrator's access identity. No synthetic assignment is persisted.
    default String useGrant(long actor, String release, String device, String channel) {
        if (actor != 1) return assignedUseGrant(actor, release, device, channel);
        return enabled(actor) == 1 && release != null && release.equals(published()) ? release : null;
    }
}
