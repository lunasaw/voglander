package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeCreateReq;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeFilterReq;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeUpdateReq;
import io.github.lunasaw.voglander.web.api.medianode.vo.MediaNodeListResp;
import io.github.lunasaw.voglander.web.api.medianode.vo.MediaNodeVO;
import java.util.List;
import org.springframework.beans.BeanUtils;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyMediaNodeController {
    private final MediaNodeController target;

    protected LegacyMediaNodeController(Class<?> owner) {
        target = LegacyScope.bindings(owner).nodeWeb();
    }

    private static MediaNodeFilterReq request(MediaNodeDO entity) {
        if (entity == null) return null;
        var request = new MediaNodeFilterReq();
        BeanUtils.copyProperties(entity, request);
        return request;
    }

    public AjaxResult deleteBatch(List<Long> list) {
        return target.deleteBatch(list);
    }

    public AjaxResult deleteByCondition(MediaNodeDO mediaNodeDO) {
        return target.deleteByCondition(request(mediaNodeDO));
    }

    public AjaxResult deleteByServerId(String key) {
        return target.deleteByServerId(key);
    }

    public AjaxResult deleteOne(Long id) {
        return target.deleteOne(id);
    }

    public AjaxResult<MediaNodeVO> getByEntity(MediaNodeDO mediaNodeDO) {
        return target.getByEntity(request(mediaNodeDO));
    }

    public AjaxResult<MediaNodeVO> getById(Long id) {
        return target.getById(id);
    }

    public AjaxResult<MediaNodeVO> getByServerId(String serverId) {
        return target.getByServerId(serverId);
    }

    public AjaxResult insert(MediaNodeCreateReq mediaNodeCreateReq) {
        return target.insert(mediaNodeCreateReq);
    }

    public AjaxResult insertBatch(List<MediaNodeCreateReq> list) {
        return target.insertBatch(list);
    }

    public AjaxResult<List<MediaNodeVO>> list(MediaNodeDO mediaNodeDO) {
        return target.list(request(mediaNodeDO));
    }

    public AjaxResult<List<MediaNodeVO>> listEnabled() {
        return target.listEnabled();
    }

    public AjaxResult<List<MediaNodeVO>> listOnline() {
        return target.listOnline();
    }

    public AjaxResult<MediaNodeListResp> listPage(int page, int size) {
        return target.listPage(page, size);
    }

    public AjaxResult<MediaNodeListResp> listPageByEntity(int page, int size, MediaNodeDO mediaNodeDO) {
        return target.listPageByEntity(page, size, request(mediaNodeDO));
    }

    public AjaxResult update(MediaNodeUpdateReq mediaNodeUpdateReq) {
        return target.update(mediaNodeUpdateReq);
    }

    public AjaxResult updateBatch(List<MediaNodeUpdateReq> list) {
        return target.updateBatch(list);
    }

    public AjaxResult updateStatus(String key, Integer status, Long id) {
        return target.updateStatus(key, status, id);
    }
}
