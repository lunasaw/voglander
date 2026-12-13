package io.github.lunasaw.voglander.web.api.zlm.assembler;

import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONReader;
import org.springframework.util.Assert;
import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyCreateReq;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyQueryReq;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyUpdateReq;
import io.github.lunasaw.voglander.web.api.zlm.vo.StreamProxyVO;
import org.springframework.stereotype.Component;
import com.alibaba.fastjson2.JSON;

import java.time.ZoneOffset;
import java.util.Map;

/**
 * 拉流代理Web层装配器
 * 负责Web层对象与业务层对象的转换，支持ZLM参数扩展模型自动映射
 *
 * @author luna
 * @since 2025-01-23
 */
@Component
public class StreamProxyWebAssembler {

    /**
     * 创建请求转DTO（支持ZLM参数扩展模型映射）
     * <p>
     * 将平铺的ZLM参数自动映射到扩展模型中，实现入参简化和扩展存储的完美结合
     * </p>
     *
     * @param createReq 创建请求
     * @return DTO对象
     */
    public StreamProxyDTO createReqToDto(StreamProxyCreateReq createReq) {
        if (createReq == null) {
            return null;
        }

        StreamProxyDTO dto = new StreamProxyDTO();

        // 设置核心业务字段
        dto.setApp(createReq.getApp());
        dto.setStream(createReq.getStream());
        dto.setUrl(createReq.getUrl());
        dto.setDescription(createReq.getDescription());
        dto.setStatus(createReq.getStatus());
        dto.setServerId(createReq.getServerId());
        // 构建ZLM扩展参数模型
        if (createReq.getStreamProxyExtendReq() != null) {
            StreamProxyDTO.ExtendObj extendObj = JSON.parseObject(JSON.toJSONString(createReq.getStreamProxyExtendReq()), StreamProxyDTO.ExtendObj.class);
            dto.setExtendObj(extendObj);
            dto.setExtend(JSON.toJSONString(dto.getExtendObj()));
        }

        return dto;
    }

    /** 批删保留原始扩展的精确匹配，拒绝会在绑定时被丢弃的条件。 */
    public StreamProxyDTO batchDeleteToDto(Map<String, Object> filters) {
        Assert.notEmpty(filters, "请指定批量删除条件");
        Assert.isTrue(!filters.containsKey("extend") || !filters.containsKey("streamProxyExtendReq"),
            "不能同时指定两种扩展条件");
        filters.forEach((key, value) -> {
            switch (key) {
                case "id", "status" -> Assert.isTrue(value != null && value.toString().matches("-?[0-9]+"),
                    "批量删除编号和状态必须为整数");
                case "app", "stream", "url", "description", "serverId", "extend" ->
                    Assert.isTrue(value instanceof String text && !text.isBlank(), "批量删除条件必须为非空字符串");
                case "streamProxyExtendReq" ->
                    Assert.isTrue(value instanceof Map<?, ?> nested && !nested.isEmpty() && nested.values().stream().noneMatch(java.util.Objects::isNull),
                        "结构化扩展条件必须为非空对象");
                default -> throw new IllegalArgumentException("不支持的批量删除条件");
            }
        });
        StreamProxyUpdateReq request;
        try {
            request = JSON.parseObject(JSON.toJSONString(filters), StreamProxyUpdateReq.class,
                JSONReader.Feature.ErrorOnUnknownProperties);
        } catch (JSONException ex) {
            throw new IllegalArgumentException("批量删除条件包含不支持的字段或格式", ex);
        }
        StreamProxyDTO dto = updateReqToDto(request);
        if (request.getExtend() != null) {
            dto.setExtend(request.getExtend());
        }
        return dto;
    }

    /**
     * 更新请求转DTO
     *
     * @param updateReq 更新请求
     * @return DTO对象
     */
    public StreamProxyDTO updateReqToDto(StreamProxyUpdateReq updateReq) {
        if (updateReq == null) {
            return null;
        }

        StreamProxyDTO dto = new StreamProxyDTO();
        dto.setId(updateReq.getId());
        dto.setApp(updateReq.getApp());
        dto.setStream(updateReq.getStream());
        dto.setUrl(updateReq.getUrl());
        dto.setDescription(updateReq.getDescription());
        dto.setStatus(updateReq.getStatus());
        dto.setServerId(updateReq.getServerId());
        if (updateReq.getStreamProxyExtendReq() != null) {
            StreamProxyDTO.ExtendObj extendObj = JSON.parseObject(JSON.toJSONString(updateReq.getStreamProxyExtendReq()), StreamProxyDTO.ExtendObj.class,
                JSONReader.Feature.SupportSmartMatch);
            dto.setExtendObj(extendObj);
            dto.setExtend(JSON.toJSONString(dto.getExtendObj()));
        }
        return dto;
    }

    /**
     * DTO转VO
     *
     * @param dto DTO对象
     * @return VO对象
     */
    public StreamProxyVO dtoToVo(StreamProxyDTO dto) {
        if (dto == null) {
            return null;
        }

        StreamProxyVO vo = new StreamProxyVO();
        vo.setId(dto.getId());
        vo.setApp(dto.getApp());
        vo.setStream(dto.getStream());
        vo.setSchema(dto.getExtendObj() == null ? null : dto.getExtendObj().getSchema());
        vo.setUrl(dto.getUrl());
        vo.setStatus(dto.getStatus());
        vo.setOnlineStatus(dto.getOnlineStatus());
        vo.setProxyKey(dto.getProxyKey());
        vo.setServerId(dto.getServerId());
        vo.setDescription(dto.getDescription());
        vo.setExtend(dto.getExtend());
        vo.setExtendObj(dto.getExtendObj());

        // 时间转换为时间戳
        if (dto.getCreateTime() != null) {
            vo.setCreateTime(dto.getCreateTime().toInstant(ZoneOffset.of("+8")).toEpochMilli());
        }
        if (dto.getUpdateTime() != null) {
            vo.setUpdateTime(dto.getUpdateTime().toInstant(ZoneOffset.of("+8")).toEpochMilli());
        }

        return vo;
    }

    /**
     * 查询请求转DTO
     * <p>
     * 将查询请求对象转换为DTO，支持灵活的查询条件组合
     * </p>
     *
     * @param queryReq 查询请求
     * @return DTO对象
     */
    public StreamProxyDTO queryReqToDto(StreamProxyQueryReq queryReq) {
        if (queryReq == null) {
            return null;
        }

        StreamProxyDTO dto = new StreamProxyDTO();
        dto.setId(queryReq.getId());
        dto.setApp(queryReq.getApp());
        dto.setStream(queryReq.getStream());
        dto.setProxyKey(queryReq.getProxyKey());
        dto.setUrl(queryReq.getUrl());
        dto.setDescription(queryReq.getDescription());
        dto.setStatus(queryReq.getStatus());
        dto.setOnlineStatus(queryReq.getOnlineStatus());
        dto.setServerId(queryReq.getServerId());

        return dto;
    }
}