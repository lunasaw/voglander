package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.RecordingPlanDO;
import io.github.lunasaw.voglander.repository.entity.RecordingRunDO;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Node calls never run inside these database operations. Epoch fields are integer milliseconds on all dialects. */
@Mapper
public interface RecordingPlanMapper extends BaseMapper<RecordingPlanDO> {
    @Select("SELECT * FROM tb_recording_plan WHERE id > #{after} AND (#{onvif}=1 OR protocol='GB28181') ORDER BY id LIMIT #{limit}")
    List<RecordingPlanDO> page(@Param("after") long after, @Param("limit") int limit, @Param("onvif") int onvif);

    @Select("""
        SELECT id FROM tb_recording_plan
        WHERE protocol=#{protocol} AND device_id=#{device} AND channel_id=#{channel}
        """)
    Long findSource(@Param("protocol") String protocol, @Param("device") String device, @Param("channel") String channel);

    @Update("""
        UPDATE tb_recording_plan SET zone_id=#{zoneId},weekdays=#{weekdays},start_at=#{startAt},
            end_at=#{endAt},enabled=#{enabled},revision=revision+1,next_due=0,
            run_state=CASE WHEN #{enabled}=0 AND run_id IS NOT NULL THEN 'STOPPING' ELSE run_state END
        WHERE id=#{id} AND revision=#{revision}
        """)
    int revise(RecordingPlanDO row);

    @Select("""
        SELECT * FROM tb_recording_plan
        WHERE next_due <= #{now} AND lease_until <= #{now} AND (enabled=1 OR run_state <> 'STOPPED')
        ORDER BY next_due,id LIMIT 32
        """)
    List<RecordingPlanDO> due(long now);

    @Update("""
        UPDATE tb_recording_plan SET next_due=#{next}
        WHERE id=#{id} AND revision=#{revision} AND next_due=#{due}
        """)
    int advance(@Param("id") long id, @Param("revision") long revision,
        @Param("due") long due, @Param("next") long next);

    @Update("""
        UPDATE tb_recording_plan SET owner_token=#{token},lease_until=#{until}
        WHERE id=#{id} AND revision=#{revision} AND lease_until <= #{now}
        """)
    int claim(@Param("id") long id, @Param("revision") long revision, @Param("token") String token,
        @Param("now") long now, @Param("until") long until);

    @Update("""
        UPDATE tb_recording_plan SET run_state=#{state},run_id=#{run},owner_token=#{nextOwner},lease_until=#{until}
        WHERE id=#{id} AND owner_token=#{token} AND lease_until > #{now}
        """)
    int transition(@Param("id") long id, @Param("token") String token, @Param("run") String run,
        @Param("state") String state, @Param("nextOwner") String nextOwner,
        @Param("now") long now, @Param("until") long until);

    @Select("SELECT * FROM tb_recording_run WHERE run_id=#{id}")
    RecordingRunDO run(String id);

    @Insert("INSERT INTO tb_recording_run(run_id,plan_id,started_at) VALUES(#{runId},#{planId},#{startedAt})")
    int start(RecordingRunDO run);

    @Update("""
        UPDATE tb_recording_run SET live_id=#{live}, acquisition=#{acquisition}, node_id=#{node}, node_pk=#{pk}, stream_name=#{stream}
        WHERE run_id=#{run} AND closed_at IS NULL AND stream_name IS NULL
        """)
    int bind(@Param("run") String run, @Param("live") String live, @Param("acquisition") String acquisition, @Param("node") String node,
        @Param("pk") long pk, @Param("stream") String stream);

    @Update("UPDATE tb_recording_run SET proxy_owned=1 WHERE run_id=#{id} AND closed_at IS NULL AND proxy_owned=0")
    int ownProxy(String id);

    @Update("UPDATE tb_recording_run SET closed_at=#{now} WHERE run_id=#{run} AND closed_at IS NULL")
    int close(@Param("run") String run, @Param("now") long now);

    @Select("""
        SELECT r.* FROM tb_recording_run r JOIN tb_recording_plan p ON r.plan_id=p.id
        WHERE p.device_id=#{device} AND p.channel_id=#{channel} AND r.node_id=#{node} AND r.node_pk=#{pk}
          AND r.stream_name=#{stream}
          AND r.proxy_owned=1 AND r.started_at <= #{start} AND r.closed_at >= #{end}
        """)
    RecordingRunDO closed(@Param("node") String node, @Param("pk") long pk, @Param("device") String device, @Param("channel") String channel,
        @Param("stream") String stream, @Param("start") long start, @Param("end") long end);
}
