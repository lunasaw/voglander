package io.github.lunasaw.voglander.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.StreamProxyDO;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 拉流代理映射器
 *
 * @author luna
 * @since 2025-01-23
 */
@Mapper
public interface StreamProxyMapper extends BaseMapper<StreamProxyDO> {

    /** 业务行与代次必须来自同一个语句快照。LEFT JOIN 让缺少代次的行显式失败。 */
    @Getter
    @Setter
    class Snapshot extends StreamProxyDO {
        private String generation;
        private String operationId;
        private Integer enabled;
    }

    @Select("""
        SELECT p.*, l.generation, l.operation_id
        FROM tb_stream_proxy p LEFT JOIN tb_stream_proxy_lifecycle l ON p.id = l.proxy_id
        ${ew.customSqlSegment}
        """)
    List<Snapshot> snapshots(@Param(Constants.WRAPPER) LambdaQueryWrapper<StreamProxyDO> query);

    /** 探测只读空闲且有代次的代理。写回时在主行之后锁住旁表，阻止新操作抢占。 */
    @Select("""
        <script>
        SELECT p.*, l.generation
        FROM tb_stream_proxy p JOIN tb_stream_proxy_lifecycle l ON p.id = l.proxy_id
        WHERE p.id=#{id} AND l.operation_id IS NULL
        <if test="lock and (_databaseId == 'mysql' or _databaseId == 'postgresql')">FOR UPDATE</if>
        </script>
        """)
    Snapshot idleProbe(@Param("id") Long id, @Param("lock") boolean lock);

    /** 保存远程意图。只有同一代的空闲目标或明确指定的待重试操作可被接管。 */
    @Update("""
        <script>
        UPDATE tb_stream_proxy_lifecycle SET operation_id=#{next}
        WHERE proxy_id=#{id} AND generation=#{generation}
        <choose>
          <when test="prior == null">AND operation_id IS NULL</when>
          <otherwise>AND operation_id=#{prior}</otherwise>
        </choose>
        </script>
        """)
    int beginOperation(@Param("id") Long id, @Param("generation") String generation,
        @Param("prior") String prior, @Param("next") String next);

    @Update("""
        UPDATE tb_stream_proxy_lifecycle SET operation_id=#{next,jdbcType=VARCHAR}
        WHERE proxy_id=#{id} AND operation_id=#{operation}
        """)
    int finishOperation(@Param("id") Long id, @Param("operation") String operation, @Param("next") String next);

    /** 同一条语句释放操作并阻断旧探测。若回调已换代，只释放自己的操作号。 */
    @Update("""
        UPDATE tb_stream_proxy_lifecycle
        SET operation_id=NULL, generation=CASE WHEN generation=#{expected} THEN #{next} ELSE generation END
        WHERE proxy_id=#{id} AND operation_id=#{operation}
        """)
    int finishStopped(@Param("id") Long id, @Param("operation") String operation,
        @Param("expected") String expected, @Param("next") String next);

    /**
     * 与触发器保持主表、旁表的加锁顺序。SQLite 在随后的代次 CAS 时获取写锁。
     * MySQL 1442 禁止主表 DML 同时读取触发器写入的旁表，不能将校验内联进主表 DML。
     */
    @Select("""
        <script>
        SELECT id FROM tb_stream_proxy WHERE id=#{id}
        <if test="_databaseId == 'mysql' or _databaseId == 'postgresql'">FOR UPDATE</if>
        </script>
        """)
    Long lockTarget(@Param("id") Long id);

    @Update("""
        <script>
        UPDATE tb_stream_proxy_lifecycle SET generation=#{next} WHERE proxy_id=#{id}
        <if test="operation != null">AND operation_id=#{operation}</if>
        </script>
        """)
    int registered(@Param("id") Long id, @Param("next") String next, @Param("operation") String operation);

    /** 仅供发起停流前的只读复查。 */
    default LambdaQueryWrapper<StreamProxyDO> owned(LambdaQueryWrapper<StreamProxyDO> query, Long id,
        String operation, String generation) {
        return query.exists("SELECT 1 FROM tb_stream_proxy_lifecycle "
            + "WHERE proxy_id={0} AND operation_id={1} AND generation={2}", id, operation, generation);
    }
}
