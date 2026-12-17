package io.github.lunasaw.voglander.compat;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.DevicePositionQueryManager;
import io.github.lunasaw.voglander.repository.device.DevicePositionQueryStore;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.web.api.device.DeviceController;
import io.github.lunasaw.voglander.web.api.device.req.DeviceEntityReq;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeFilterReq;
import io.github.lunasaw.voglander.web.api.medianode.vo.MediaNodeListResp;
import io.github.lunasaw.voglander.web.api.medianode.vo.MediaNodeVO;
import java.util.List;
import org.springframework.beans.BeanUtils;
import org.springframework.jdbc.core.JdbcTemplate;

/** Old Java argument types only. Mapping, validation and business decisions stay on the current controller. */
public final class ControllerCalls {
    private ControllerCalls() {}

    private static <T> T request(Object row, T request) {
        if (row == null) return null;
        BeanUtils.copyProperties(row, request);
        return request;
    }

    public static AjaxResult getAccountByEntity(DeviceController self, DeviceDO row) {
        return self.getAccountByEntity(request(row, new DeviceEntityReq()));
    }

    public static AjaxResult getByEntity(DeviceController self, DeviceDO row) {
        return self.getByEntity(request(row, new DeviceEntityReq()));
    }

    public static AjaxResult list(DeviceController self, DeviceDO row) {
        return self.list(request(row, new DeviceEntityReq()));
    }

    public static AjaxResult listPageByEntity(DeviceController self, int page, int size, DeviceDO row) {
        return self.listPageByEntity(page, size, request(row, new DeviceEntityReq()));
    }

    public static AjaxResult deleteByCondition(MediaNodeController self, MediaNodeDO row) {
        return self.deleteByCondition(request(row, new MediaNodeFilterReq()));
    }

    public static AjaxResult<MediaNodeVO> getByEntity(MediaNodeController self, MediaNodeDO row) {
        return self.getByEntity(request(row, new MediaNodeFilterReq()));
    }

    public static AjaxResult<List<MediaNodeVO>> list(MediaNodeController self, MediaNodeDO row) {
        return self.list(request(row, new MediaNodeFilterReq()));
    }

    public static AjaxResult<MediaNodeListResp> listPageByEntity(MediaNodeController self, int page, int size,
            MediaNodeDO row) {
        return self.listPageByEntity(page, size, request(row, new MediaNodeFilterReq()));
    }

    public static DevicePositionQueryManager positions(JdbcTemplate jdbc) {
        return new DevicePositionQueryManager(new DevicePositionQueryStore(jdbc));
    }
}
