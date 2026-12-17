package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.req.DeviceCreateReq;
import io.github.lunasaw.voglander.web.api.device.req.DeviceEntityReq;
import io.github.lunasaw.voglander.web.api.device.req.DevicePageReq;
import io.github.lunasaw.voglander.web.api.device.req.DeviceUpdateReq;
import java.util.List;
import org.springframework.beans.BeanUtils;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyDeviceController {
    private final DeviceController target;

    protected LegacyDeviceController(Class<?> owner) {
        target = LegacyScope.bindings(owner).deviceWeb();
    }

    private static DeviceEntityReq request(DeviceDO entity) {
        if (entity == null) return null;
        var request = new DeviceEntityReq();
        BeanUtils.copyProperties(entity, request);
        return request;
    }

    public AjaxResult deleteBatch(List<Long> list) {
        return target.deleteBatch(list);
    }

    public AjaxResult deleteOne(Long id) {
        return target.deleteOne(id);
    }

    public AjaxResult getAccount() {
        return target.getAccount();
    }

    public AjaxResult getAccountByEntity(DeviceDO deviceDO) {
        return target.getAccountByEntity(request(deviceDO));
    }

    public AjaxResult getByEntity(DeviceDO deviceDO) {
        return target.getByEntity(request(deviceDO));
    }

    public AjaxResult getById(Long id) {
        return target.getById(id);
    }

    public AjaxResult getPage(DevicePageReq devicePageReq, int page, int size) {
        return target.getPage(devicePageReq, page, size);
    }

    public AjaxResult insert(DeviceCreateReq deviceCreateReq) {
        return target.insert(deviceCreateReq);
    }

    public AjaxResult insertBatch(List<DeviceCreateReq> list) {
        return target.insertBatch(list);
    }

    public AjaxResult list(DeviceDO deviceDO) {
        return target.list(request(deviceDO));
    }

    public AjaxResult listPage(int page, int size) {
        return target.listPage(page, size);
    }

    public AjaxResult listPageByEntity(int page, int size, DeviceDO deviceDO) {
        return target.listPageByEntity(page, size, request(deviceDO));
    }

    public AjaxResult update(DeviceUpdateReq deviceUpdateReq) {
        return target.update(deviceUpdateReq);
    }

    public AjaxResult updateBatch(List<DeviceUpdateReq> list) {
        return target.updateBatch(list);
    }
}
