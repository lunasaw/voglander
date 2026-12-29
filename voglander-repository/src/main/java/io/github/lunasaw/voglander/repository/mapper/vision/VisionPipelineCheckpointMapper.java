package io.github.lunasaw.voglander.repository.mapper.vision;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineCheckpointDO;

@Mapper
public interface VisionPipelineCheckpointMapper extends BaseMapper<VisionPipelineCheckpointDO> {
}
