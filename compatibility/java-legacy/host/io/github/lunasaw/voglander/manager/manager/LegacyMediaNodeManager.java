package io.github.lunasaw.voglander.manager.manager;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.compat.LegacyScope;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.qo.MediaNodeQuery;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import java.util.List;

/** Explicit client API. The host supplies the current application bean. */
public abstract class LegacyMediaNodeManager {
    private final MediaNodeManager target;

    protected LegacyMediaNodeManager(Class<?> owner) {
        target = LegacyScope.bindings(owner).nodes();
    }

    private static MediaNodeQuery criteria(MediaNodeDO node) {
        return new MediaNodeQuery(node.getServerId(), node.getName(), node.getHost(),
            node.getEnabled(), node.getStatus());
    }

    public int batchCreateMediaNode(List<MediaNodeDTO> list) {
        return target.batchCreateMediaNode(list);
    }

    public int batchDeleteMediaNode(List<Long> list) {
        return target.batchDeleteMediaNode(list);
    }

    public int batchUpdateMediaNode(List<MediaNodeDTO> list) {
        return target.batchUpdateMediaNode(list);
    }

    public Long createMediaNode(MediaNodeDTO mediaNodeDTO) {
        return target.createMediaNode(mediaNodeDTO);
    }

    public int deleteMediaNodeByCondition(MediaNodeDO mediaNodeDO) {
        return target.deleteMediaNodeByCondition(criteria(mediaNodeDO));
    }

    public boolean deleteMediaNodeById(Long id) {
        return target.deleteMediaNodeById(id);
    }

    public boolean deleteMediaNodeByServerId(String key) {
        return target.deleteMediaNodeByServerId(key);
    }

    public MediaNodeDO getById(Long id) {
        return target.getById(id);
    }

    public MediaNodeDO getByServerId(String serverId) {
        return target.getByServerId(serverId);
    }

    public MediaNodeDTO getDTOByServerId(String key) {
        return target.getDTOByServerId(key);
    }

    public List<MediaNodeDTO> getEnabledAndOnlineNodes() {
        return target.getEnabledAndOnlineNodes();
    }

    public List<MediaNodeDTO> getEnabledNodes() {
        return target.getEnabledNodes();
    }

    public MediaNodeDTO getMediaNodeDTOByEntity(MediaNodeDO mediaNodeDO) {
        return target.getMediaNodeDTOByEntity(criteria(mediaNodeDO));
    }

    public MediaNodeDTO getMediaNodeDTOById(Long id) {
        return target.getMediaNodeDTOById(id);
    }

    public List<MediaNodeDTO> getOnlineNodes() {
        return target.getOnlineNodes();
    }

    public List<MediaNodeDTO> listMediaNodeDTO(MediaNodeDO mediaNodeDO) {
        return target.listMediaNodeDTO(criteria(mediaNodeDO));
    }

    public Page<MediaNodeDTO> pageQuery(int page, int size, QueryWrapper<MediaNodeDO> queryWrapper) {
        return target.queryNodePage(page, size, queryWrapper);
    }

    public Page<MediaNodeDTO> pageQuerySimple(int page, int size) {
        return target.pageQuerySimple(page, size);
    }

    public Long saveOrUpdateNodeStatus(String serverId, String secret, Long keepalive, String host, String name) {
        return target.saveOrUpdateNodeStatus(serverId, secret, keepalive, host, name);
    }

    public Long updateMediaNode(MediaNodeDTO mediaNodeDTO) {
        return target.updateMediaNode(mediaNodeDTO);
    }

    public void updateNodeOffline(String key) {
        target.updateNodeOffline(key);
    }

    public void updateNodeStatus(String key, Integer status, Long id) {
        target.updateNodeStatus(key, status, id);
    }
}
