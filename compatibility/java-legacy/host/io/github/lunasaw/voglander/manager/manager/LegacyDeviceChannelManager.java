package io.github.lunasaw.voglander.manager.manager;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyDeviceChannelManager {
    final DeviceChannelManager target;

    protected LegacyDeviceChannelManager(Class<?> owner) {
        target = LegacyScope.bindings(owner).channels();
    }

    public Long add(DeviceChannelDTO deviceChannelDTO) {
        return target.add(deviceChannelDTO);
    }

    public int batchCreateDeviceChannel(List<DeviceChannelDTO> list) {
        return target.batchCreateDeviceChannel(list);
    }

    public int batchUpdateDeviceChannel(List<DeviceChannelDTO> list) {
        return target.batchUpdateDeviceChannel(list);
    }

    public int batchUpsert(List<DeviceChannelDTO> list) {
        return target.batchUpsert(list);
    }

    public int batchUpsertWithStatus(String key, List<DeviceChannelDTO> list) {
        return target.batchUpsertWithStatus(key, list);
    }

    public int cascadeOffline(String key) {
        return target.cascadeOffline(key);
    }

    public long countByDeviceId(String key) {
        return target.countByDeviceId(key);
    }

    public Map<String, Long> countByDeviceIds(Collection<String> collection) {
        return target.countByDeviceIds(collection);
    }

    public Long createDeviceChannel(DeviceChannelDTO deviceChannelDTO) {
        return target.createDeviceChannel(deviceChannelDTO);
    }

    public Boolean deleteBatch(DeviceChannelDTO deviceChannelDTO) {
        return target.deleteBatch(deviceChannelDTO);
    }

    public Boolean deleteDeviceChannel(String key, String key2) {
        return target.deleteDeviceChannel(key, key2);
    }

    public Boolean deleteOne(DeviceChannelDTO deviceChannelDTO) {
        return target.deleteOne(deviceChannelDTO);
    }

    public DeviceChannelDTO get(DeviceChannelDTO deviceChannelDTO) {
        return target.get(deviceChannelDTO);
    }

    public DeviceChannelDO getByDeviceId(String deviceId, String channelId) {
        return target.getByDeviceId(deviceId, channelId);
    }

    public DeviceChannelDTO getDeviceChannelDTOByEntity(DeviceChannelDO deviceChannelDO) {
        return target.getDeviceChannelDTOByEntity(deviceChannelDO);
    }

    public DeviceChannelDTO getDeviceChannelDTOById(Long id) {
        return target.getDeviceChannelDTOById(id);
    }

    public DeviceChannelDTO getDtoByDeviceId(String deviceId, String channelId) {
        return target.getDtoByDeviceId(deviceId, channelId);
    }

    public Page<DeviceChannelDTO> getPage(DeviceChannelDTO deviceChannelDTO, int page, int size) {
        return target.getPage(deviceChannelDTO, page, size);
    }

    public boolean hasListedChannel(String key) {
        return target.hasListedChannel(key);
    }

    public List<DeviceChannelDTO> listDeviceChannelDTO(DeviceChannelDO deviceChannelDO) {
        return target.listDeviceChannelDTO(deviceChannelDO);
    }

    public Page<DeviceChannelDTO> pageQuery(int page, int size, QueryWrapper<DeviceChannelDO> queryWrapper) {
        return target.pageQuery(page, size, queryWrapper);
    }

    public Page<DeviceChannelDTO> pageQuerySimple(int page, int size) {
        return target.pageQuerySimple(page, size);
    }

    public boolean patchChannelStatus(String deviceId, String channelId, Integer status, LocalDateTime time, String source) {
        return target.patchChannelStatus(deviceId, channelId, status, time, source);
    }

    public boolean promoteOnlineIfOffline(String key, String key2, LocalDateTime time) {
        return target.promoteOnlineIfOffline(key, key2, time);
    }

    public Long saveOrUpdate(DeviceChannelDTO deviceChannelDTO) {
        return target.saveOrUpdate(deviceChannelDTO);
    }

    public Long update(DeviceChannelDTO deviceChannelDTO, DeviceChannelDTO deviceChannelDTO2) {
        return target.update(deviceChannelDTO, deviceChannelDTO2);
    }

    public Long updateById(Long id, DeviceChannelDTO deviceChannelDTO) {
        return target.updateById(id, deviceChannelDTO);
    }

    public Long updateDeviceChannel(DeviceChannelDTO deviceChannelDTO) {
        return target.updateDeviceChannel(deviceChannelDTO);
    }

    public void updateStatus(String key, String key2, int value) {
        target.updateStatus(key, key2, value);
    }
}
