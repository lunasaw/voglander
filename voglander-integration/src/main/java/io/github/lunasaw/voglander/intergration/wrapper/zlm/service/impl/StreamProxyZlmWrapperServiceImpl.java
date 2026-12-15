package io.github.lunasaw.voglander.intergration.wrapper.zlm.service.impl;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

import com.luna.common.dto.ResultDTO;
import com.luna.common.dto.ResultDTOUtils;
import com.luna.common.dto.constant.ResultCode;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.lunasaw.voglander.intergration.wrapper.common.WrapperExceptionHandler;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.common.ZlmWrapperValidator;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.StreamProxyZlmWrapperService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.MediaOnlineRequest;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.StreamProxyDeleteRequest;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.StreamProxyRequest;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.entity.MediaOnlineStatus;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.StreamKey;
import io.github.lunasaw.zlm.entity.StreamProxyItem;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * todo 这里确定已经包装了ResultDTO返回，所以业务使用的时候不需要在判断外部错误了，只需要获取模型，判断是否为null
 * Stream Proxy ZLM 包装服务实现
 * <p>
 * 简单的 ZLM API 包装层，仅负责参数校验和异常处理。
 * 遵循 Wrapper 层设计原则：参数验证 + 异常捕获，业务逻辑委托给底层 API。
 * </p>
 * 
 * @author luna
 * @since 2025-01-23
 */
@Slf4j
@Service
public class StreamProxyZlmWrapperServiceImpl implements StreamProxyZlmWrapperService {

    @CircuitBreaker(name = "zlm", fallbackMethod = "addStreamProxyFallback")
    @Override
    public ResultDTO<StreamKey> addStreamProxy(StreamProxyRequest request) {
        return WrapperExceptionHandler.executeWithExceptionHandling(() -> {
            WrapperExceptionHandler.validateRequest(request, "流代理请求参数");
            ZlmWrapperValidator.validateZlmConnection(request.getHost(), request.getSecret());
            WrapperExceptionHandler.validateRequest(request.getStreamProxyItem(), "流代理配置");
            StreamProxyItem streamProxyItem = request.getStreamProxyItem();
            ZlmWrapperValidator.validateAppAndStream(streamProxyItem.getApp(), streamProxyItem.getStream());
            ZlmWrapperValidator.validateStreamUrl(streamProxyItem.getUrl());
            ServerResponse<StreamKey> response = ZlmRestService.addStreamProxy(request.getHost(), request.getSecret(), streamProxyItem);
            if (response == null || response.getCode() != 0 || response.getData() == null) {
                log.error("ZLM API调用失败 - 添加流代理: {}", response != null ? response.getMsg() : "响应为空");
                return null;
            }
            return response.getData();
        }, "添加流代理");
    }

    public ResultDTO<StreamKey> addStreamProxyFallback(StreamProxyRequest request, Throwable t) {
        log.warn("添加流代理熔断降级: {}", t.getMessage());
        @SuppressWarnings("unchecked")
        final ResultDTO result = ResultDTOUtils.failure(ResultCode.ERROR_SYSTEM_EXCEPTION, "ZLM服务不可用");
        return result;
    }

    /** 媒体离线时代理仍可自动重拉。SDK 的删除标记只确认执行当时的结果。 */
    @Override
    public boolean confirmsProxyAbsent(StreamProxyDeleteRequest request) {
        String body = ZlmRestService.doApi(request.getHost(), request.getSecret(),
            "/index/api/listStreamProxy", new HashMap<>());
        JSONObject reply = JSON.parseObject(body);
        if (reply == null || !Integer.valueOf(0).equals(reply.get("code"))) {
            return false;
        }
        // 实测空列表省略 data。显式 null、异常行和重复键都不能证明目标已消失。
        if (!reply.containsKey("data")) {
            return true;
        }
        if (!(reply.get("data") instanceof List<?> rows)) {
            return false;
        }
        var keys = new HashSet<String>();
        for (Object item : rows) {
            if (!(item instanceof JSONObject row) || !(row.get("key") instanceof String key)
                || key.isBlank() || !keys.add(key) || key.equals(request.getProxyKey())) {
                return false;
            }
        }
        return true;
    }

    @CircuitBreaker(name = "zlm", fallbackMethod = "deleteStreamProxyFallback")
    @Override
    public ResultDTO<StreamKey.StringDelFlag> deleteStreamProxy(StreamProxyDeleteRequest request) {
        return WrapperExceptionHandler.executeWithExceptionHandling(() -> {
            WrapperExceptionHandler.validateRequest(request, "流代理删除请求参数");
            ZlmWrapperValidator.validateZlmConnection(request.getHost(), request.getSecret());
            ZlmWrapperValidator.validateProxyKey(request.getProxyKey());
            ServerResponse<StreamKey.StringDelFlag> response = ZlmRestService.delStreamProxy(request.getHost(), request.getSecret(), request.getProxyKey());
            if (response == null || response.getCode() != 0) {
                log.error("ZLM API调用失败 - 删除流代理: {}", response != null ? response.getMsg() : "响应为空");
                return null;
            }
            return response.getData();
        }, "删除流代理");
    }

    public ResultDTO<StreamKey.StringDelFlag> deleteStreamProxyFallback(StreamProxyDeleteRequest request, Throwable t) {
        log.warn("删除流代理熔断降级: {}", t.getMessage());
        @SuppressWarnings("unchecked")
        final ResultDTO result = ResultDTOUtils.failure(ResultCode.ERROR_SYSTEM_EXCEPTION, "ZLM服务不可用");
        return result;
    }

    @CircuitBreaker(name = "zlm", fallbackMethod = "isMediaOnlineFallback")
    @Override
    public ResultDTO<MediaOnlineStatus> isMediaOnline(MediaOnlineRequest request) {
        return WrapperExceptionHandler.executeWithExceptionHandling(() -> {
            WrapperExceptionHandler.validateRequest(request, "媒体在线状态查询请求参数");
            ZlmWrapperValidator.validateZlmConnection(request.getHost(), request.getSecret());
            WrapperExceptionHandler.validateRequest(request.getMediaReq(), "媒体查询请求");
            MediaReq mediaReq = request.getMediaReq();
            ZlmWrapperValidator.validateMedia(mediaReq.getApp(), mediaReq.getStream(), mediaReq.getSchema(), mediaReq.getVhost());
            MediaOnlineStatus status = ZlmRestService.isMediaOnline(request.getHost(), request.getSecret(), mediaReq);
            if (status == null) {
                log.error("ZLM API调用失败 - 查询媒体在线状态: 响应为空");
                return null;
            }
            return status;
        }, "查询媒体在线状态");
    }

    public ResultDTO<MediaOnlineStatus> isMediaOnlineFallback(MediaOnlineRequest request, Throwable t) {
        log.warn("查询媒体在线状态熔断降级: {}", t.getMessage());
        @SuppressWarnings("unchecked")
        final ResultDTO result = ResultDTOUtils.failure(ResultCode.ERROR_SYSTEM_EXCEPTION, "ZLM服务不可用");
        return result;
    }
}