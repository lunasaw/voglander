package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.RecordingStorageDO;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface RecordingStorageMapper extends BaseMapper<RecordingStorageDO> {
    @Select("SELECT * FROM tb_recording_storage WHERE binding_key=#{key}")
    RecordingStorageDO get(@Param("key") String key);

    @Insert("""
        INSERT INTO tb_recording_storage(binding_key,node_id,revision,retention_days,enabled)
        VALUES(#{key},#{node},1,#{days},#{enabled})
        """)
    int create(@Param("key") String key, @Param("node") String node, @Param("days") int days, @Param("enabled") int enabled);

    @Update("""
        UPDATE tb_recording_storage
        SET revision=revision+1, retention_days=#{days}, enabled=#{enabled}, next_due=0, scan_after='',
            failed_count=failed_count+CASE WHEN run_state='RUNNING' THEN 1 ELSE 0 END,
            run_state=CASE WHEN run_state='RUNNING' THEN 'FAILED' ELSE run_state END,
            owner_token=NULL, lease_until=0
        WHERE binding_key=#{key} AND node_id=#{node} AND revision=#{revision} AND pending_key IS NULL
        """)
    int revise(@Param("key") String key, @Param("node") String node, @Param("revision") long revision,
               @Param("days") int days, @Param("enabled") int enabled);

    @Select("""
        SELECT * FROM tb_recording_storage WHERE enabled=1 AND next_due<=#{now}
            AND pending_key IS NULL AND lease_until<=#{now}
        ORDER BY next_due,binding_key LIMIT 16
        """)
    List<RecordingStorageDO> due(@Param("now") long now);

    @Update("""
        UPDATE tb_recording_storage SET next_due=#{next}
        WHERE binding_key=#{key} AND revision=#{revision} AND enabled=1 AND next_due=#{due}
            AND pending_key IS NULL AND lease_until<=#{now}
        """)
    int submit(@Param("key") String key, @Param("revision") long revision, @Param("due") long due,
               @Param("now") long now, @Param("next") long next);

    @Update("""
        UPDATE tb_recording_storage SET last_slot=#{slot},owner_token=#{token},lease_until=#{end},
            run_revision=revision,run_state='RUNNING',deleted_count=0,deleted_bytes=0,failed_count=0
        WHERE binding_key=#{key} AND revision=#{revision} AND enabled=1 AND next_due=#{slot}
            AND pending_key IS NULL AND lease_until<=#{now} AND last_slot<#{slot}
        """)
    int claim(@Param("key") String key, @Param("revision") long revision, @Param("slot") long slot,
              @Param("token") String token, @Param("now") long now, @Param("end") long end);

    @Update("""
        UPDATE tb_recording_storage SET pending_key=#{segment},lease_until=#{end}
        WHERE binding_key=#{key} AND revision=#{revision} AND enabled=1 AND owner_token=#{token}
            AND pending_key IS NULL AND lease_until>#{now}
        """)
    int pin(@Param("key") String key, @Param("revision") long revision, @Param("token") String token,
            @Param("segment") String segment, @Param("now") long now, @Param("end") long end);

    @Update("""
        UPDATE tb_recording_storage SET pending_key=NULL,deleted_count=deleted_count+#{deleted},
            deleted_bytes=deleted_bytes+#{bytes}
        WHERE binding_key=#{key} AND owner_token=#{token} AND pending_key=#{segment}
        """)
    int release(@Param("key") String key, @Param("token") String token, @Param("segment") String segment,
                @Param("deleted") int deleted, @Param("bytes") long bytes);

    @Update("""
        UPDATE tb_recording_storage SET owner_token=NULL,lease_until=0,scan_after=#{cursor},
            run_state=CASE WHEN failed_count>0 OR #{failed}>0 THEN 'FAILED' ELSE 'SUCCEEDED' END,
            failed_count=failed_count+#{failed}
        WHERE binding_key=#{key} AND owner_token=#{token} AND pending_key IS NULL
        """)
    int finish(@Param("key") String key, @Param("token") String token, @Param("cursor") String cursor,
               @Param("failed") int failed);
}
