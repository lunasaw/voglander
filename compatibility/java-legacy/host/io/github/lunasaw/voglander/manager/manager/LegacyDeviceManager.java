package io.github.lunasaw.voglander.manager.manager;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceQueryDTO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyDeviceManager {
    final DeviceManager target;
    private final DeviceAssembler assembler = new DeviceAssembler();

    protected LegacyDeviceManager(Class<?> owner) {
        target = LegacyScope.bindings(owner).devices();
    }

    public Long add(DeviceDTO deviceDTO) {
        return target.add(deviceDTO);
    }

    public int batchCreateDevice(List<DeviceDTO> list) {
        return target.batchCreateDevice(list);
    }

    public int batchUpdateDevice(List<DeviceDTO> list) {
        return target.batchUpdateDevice(list);
    }

    public void clearCoalesceCache(String key) {
        target.clearCoalesceCache(key);
    }

    public Long createDevice(DeviceDTO deviceDTO) {
        return target.createDevice(deviceDTO);
    }

    public Boolean deleteBatch(DeviceDTO deviceDTO) {
        return target.deleteBatch(deviceDTO);
    }

    public boolean deleteBatchByIds(List<Long> list) {
        return target.deleteBatchByIds(list);
    }

    public Boolean deleteDevice(String key) {
        return target.deleteDevice(key);
    }

    public Boolean deleteOne(DeviceDTO deviceDTO) {
        return target.deleteOne(deviceDTO);
    }

    public void drainDelayedEvictions() {
        target.drainDelayedEvictions();
    }

    public DeviceDTO get(DeviceDTO deviceDTO) {
        return target.get(deviceDTO);
    }

    public DeviceDO getByDeviceId(String deviceId) {
        DeviceDTO device = target.getByDeviceId(deviceId);
        return device == null ? null : assembler.toDeviceDO(device);
    }

    public DeviceDTO getDeviceDTOByEntity(DeviceDO deviceDO) {
        return target.get(assembler.toDeviceDTO(deviceDO));
    }

    public DeviceDTO getDeviceDTOById(Long id) {
        return target.getDeviceDTOById(id);
    }

    public DeviceDTO getDtoByDeviceId(String deviceId) {
        return target.getDtoByDeviceId(deviceId);
    }

    public Page<DeviceDTO> getPage(DeviceDTO deviceDTO, int page, int size) {
        return target.getPage(deviceDTO, page, size);
    }

    public Page<DeviceDTO> getPage(DeviceQueryDTO deviceQueryDTO, int page, int size) {
        return target.getPage(deviceQueryDTO, page, size);
    }

    public List<DeviceDO> list() {
        return target.list();
    }

    public List<DeviceDTO> listDeviceDTO(DeviceDO deviceDO) {
        return target.listDeviceDTO(deviceDO == null ? new DeviceDTO() : assembler.toDeviceDTO(deviceDO));
    }

    public Page<DeviceDTO> pageQuery(int page, int size, QueryWrapper<DeviceDO> queryWrapper) {
        if (queryWrapper == null) return target.pageQuerySimple(page, size);
        return target.queryDevicePage(queryWrapper.lambda().orderByDesc(DeviceDO::getCreateTime), page, size);
    }

    public Page<DeviceDTO> pageQuerySimple(int page, int size) {
        return target.pageQuerySimple(page, size);
    }

    public void patchExtendInfo(String key, Consumer<DeviceDTO.ExtendInfo> consumer) {
        target.patchExtendInfo(key, consumer);
    }

    public void patchLiveness(String key, Integer status, LocalDateTime time) {
        target.patchLiveness(key, status, time);
    }

    public void patchLivenessWithCoalesce(String key, Integer status, LocalDateTime time) {
        target.patchLivenessWithCoalesce(key, status, time);
    }

    public void patchOfflineTerminal(String key) {
        target.patchOfflineTerminal(key);
    }

    public Long saveOrUpdate(DeviceDTO deviceDTO) {
        return target.saveOrUpdate(deviceDTO);
    }

    public Long update(DeviceDTO deviceDTO, DeviceDTO deviceDTO2) {
        return target.update(deviceDTO, deviceDTO2);
    }

    public Long updateById(Long id, DeviceDTO deviceDTO) {
        return target.updateById(id, deviceDTO);
    }

    public Long updateDevice(DeviceDTO deviceDTO) {
        return target.updateDevice(deviceDTO);
    }

    public void updateStatus(String key, int value) {
        target.updateStatus(key, value);
    }
}
