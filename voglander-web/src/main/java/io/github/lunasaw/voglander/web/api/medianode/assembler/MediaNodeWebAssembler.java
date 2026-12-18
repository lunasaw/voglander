package io.github.lunasaw.voglander.web.api.medianode.assembler;

import com.baomidou.mybatisplus.core.metadata.IPage;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeCreateReq;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeFilterReq;
import io.github.lunasaw.voglander.web.api.medianode.req.MediaNodeUpdateReq;
import io.github.lunasaw.voglander.web.api.medianode.vo.MediaNodeListResp;
import io.github.lunasaw.voglander.web.api.medianode.vo.MediaNodeVO;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 流媒体节点Web层转换器
 * 负责处理 Web 层 Req -> DTO 的转换
 *
 * @author luna
 * @since 2025-01-23
 */
@Component
public class MediaNodeWebAssembler {

    /** 分页包含零值、false 和空字符串，勿套用新增或编辑默认值。 */
    public static MediaNodeDTO toPageFilter(MediaNodeFilterReq filter) {
        if (filter == null) {
            return null;
        }
        var dto = new MediaNodeDTO();
        dto.setId(filter.getId());
        dto.setCreateTime(filter.getCreateTime());
        dto.setUpdateTime(filter.getUpdateTime());
        dto.setServerId(filter.getServerId());
        dto.setName(filter.getName());
        dto.setHost(filter.getHost());
        dto.setSecret(filter.getSecret());
        dto.setEnabled(filter.getEnabled());
        dto.setHookEnabled(filter.getHookEnabled());
        dto.setWeight(filter.getWeight());
        dto.setKeepalive(filter.getKeepalive());
        dto.setStatus(filter.getStatus());
        dto.setDescription(filter.getDescription());
        dto.setExtend(filter.getExtend());
        return dto;
    }

    /**
     * MediaNodeCreateReq -> MediaNodeDTO
     *
     * @param createReq 创建请求
     * @return MediaNodeDTO
     */
    public MediaNodeDTO toMediaNodeDTO(MediaNodeCreateReq createReq) {
        if (createReq == null) {
            return null;
        }
        MediaNodeDTO dto = new MediaNodeDTO();
        dto.setServerId(createReq.getServerId());
        dto.setName(createReq.getName());
        dto.setHost(createReq.getHost());
        dto.setSecret(createReq.getSecret());
        dto.setEnabled(createReq.getEnabled());
        dto.setHookEnabled(createReq.getHookEnabled());
        dto.setWeight(createReq.getWeight());
        dto.setDescription(createReq.getDescription());
        dto.setExtend(createReq.getExtend());
        return dto;
    }

    /**
     * MediaNodeUpdateReq -> MediaNodeDTO
     *
     * @param updateReq 更新请求
     * @return MediaNodeDTO
     */
    public MediaNodeDTO toMediaNodeDTO(MediaNodeUpdateReq updateReq) {
        if (updateReq == null) {
            return null;
        }
        MediaNodeDTO dto = new MediaNodeDTO();
        dto.setId(updateReq.getId());
        dto.setServerId(updateReq.getServerId());
        dto.setName(updateReq.getName());
        dto.setHost(updateReq.getHost());
        dto.setSecret(updateReq.getSecret());
        dto.setEnabled(updateReq.getEnabled());
        dto.setHookEnabled(updateReq.getHookEnabled());
        dto.setWeight(updateReq.getWeight());
        dto.setDescription(updateReq.getDescription());
        dto.setExtend(updateReq.getExtend());
        return dto;
    }

    /**
     * 批量转换 MediaNodeCreateReq -> MediaNodeDTO
     *
     * @param createReqList 创建请求列表
     * @return MediaNodeDTO列表
     */
    public List<MediaNodeDTO> toMediaNodeDTOList(List<MediaNodeCreateReq> createReqList) {
        if (createReqList == null) {
            return null;
        }
        return createReqList.stream()
                .map(this::toMediaNodeDTO)
                .collect(Collectors.toList());
    }

    /**
     * 批量转换 MediaNodeUpdateReq -> MediaNodeDTO
     *
     * @param updateReqList 更新请求列表
     * @return MediaNodeDTO列表
     */
    public List<MediaNodeDTO> toUpdateMediaNodeDTOList(List<MediaNodeUpdateReq> updateReqList) {
        if (updateReqList == null) {
            return null;
        }
        return updateReqList.stream()
                .map(this::toMediaNodeDTO)
                .collect(Collectors.toList());
    }

    /**
     * 节点分页结果转列表响应。
     */
    public static MediaNodeListResp toListResp(IPage<MediaNodeDTO> page) {
        List<MediaNodeVO> items = page.getRecords().stream().map(MediaNodeVO::convertVO).toList();
        return new MediaNodeListResp(items, page.getTotal());
    }
}