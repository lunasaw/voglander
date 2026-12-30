package io.github.lunasaw.voglander.repository.mapper.vision;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPluginContractDO;

@Mapper
public interface VisionPluginContractMapper extends BaseMapper<VisionPluginContractDO> {
    record Pin(String site, String pluginId, String version, String manifestSha256, String ports,
               String capabilities, String digest, String executor, String entrypoint) { }

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
        SELECT site_key,plugin_id,plugin_version,manifest_sha256,ports_json,capabilities_json,
               contract_sha256,executor_type,entrypoint
        FROM tb_vision_plugin_contract WHERE contract_id=#{id}
        """)
    Pin pin(@Param("id") String id);
}
