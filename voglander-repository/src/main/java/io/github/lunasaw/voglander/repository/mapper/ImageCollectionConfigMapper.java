package io.github.lunasaw.voglander.repository.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

import io.github.lunasaw.voglander.repository.entity.ImageCollectionConfigDO;

@Mapper
public interface ImageCollectionConfigMapper extends BaseMapper<ImageCollectionConfigDO> {
    @org.apache.ibatis.annotations.Insert("INSERT INTO tb_image_collection_region_scope(task_id,region_version,region_code) VALUES(#{taskId},#{version},#{code})")
    int insertRegionScope(@Param("taskId") String taskId, @Param("version") String version, @Param("code") String code);
    @org.apache.ibatis.annotations.Select("SELECT region_code FROM tb_image_collection_region_scope WHERE task_id=#{taskId} AND region_version=#{version}")
    List<String> selectRegionScope(@Param("taskId") String taskId, @Param("version") String version);
    int insertIfAbsent(@Param("config") ImageCollectionConfigDO config);
    ImageCollectionConfigDO selectByTaskId(@Param("taskId") String taskId);
    List<ImageCollectionConfigDO> selectByCamera(@Param("deviceId") String deviceId,
        @Param("channelId") String channelId);
    com.baomidou.mybatisplus.extension.plugins.pagination.Page<ImageCollectionConfigDO> selectPageByCamera(
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<ImageCollectionConfigDO> page,
        @Param("deviceId") String deviceId, @Param("channelId") String channelId);
}
