package io.github.lunasaw.voglander.service.stream.impl;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import com.luna.common.dto.ResultDTO;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.PushProxyZlmWrapperService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.MediaOnlineRequest;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.PushProxyDeleteRequest;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.PushProxyRequest;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.dto.PushProxyState;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.PushProxyDTO;
import io.github.lunasaw.voglander.manager.domaon.qo.MediaNodeQuery;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.voglander.service.stream.PushProxyBizService;
import io.github.lunasaw.zlm.entity.MediaOnlineStatus;
import io.github.lunasaw.zlm.entity.StreamKey;
import io.github.lunasaw.zlm.entity.StreamPusherItem;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import lombok.extern.slf4j.Slf4j;

/**
 * Push Proxy 业务服务实现
 * <p>
 * 提供推流代理的高级业务逻辑，包括节点选择、推流管理、状态同步等功能
 * </p>
 *
 * @author luna
 * @since 2025-01-23
 */
@Slf4j
@Service
public class PushProxyBizServiceImpl implements PushProxyBizService {

    @Autowired
    private PushProxyManager           pushProxyManager;

    @Autowired
    private MediaNodeManager           mediaNodeManager;

    @Autowired
    private PushProxyZlmWrapperService zlmWrapperService;

    @Override
    public Long createPushProxyWithSpecificNode(PushProxyDTO pushProxyDTO) {
        Assert.notNull(pushProxyDTO, "推流代理配置不能为空");
        Assert.hasText(pushProxyDTO.getServerId(), "节点ID不能为空");

        String serverId = pushProxyDTO.getServerId();
        log.info("开始创建推流代理（指定节点） - 应用: {}, 流: {}, 目标地址: {}, 节点: {}",
            pushProxyDTO.getApp(), pushProxyDTO.getStream(), pushProxyDTO.getDstUrl(), serverId);

        // 获取节点信息
        MediaNodeDTO node = mediaNodeManager.getDTOByServerId(serverId);
        if (node == null || !node.getEnabled()) {
            log.error("创建推流代理失败：节点不存在或未启用 - 节点ID: {}", serverId);
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION, "节点不存在或未启用");
        }

        // 首先保存到数据库
        Long proxyId = pushProxyManager.createPushProxy(pushProxyDTO);
        try {
            // 创建ZLM推流代理
            boolean started = startPushProxy(proxyId);
            if (!started) {
                log.warn("推流代理创建成功但启动失败 - ID: {}, 应用: {}, 流: {}",
                    proxyId, pushProxyDTO.getApp(), pushProxyDTO.getStream());
            }

            log.info("创建推流代理成功 - ID: {}, 应用: {}, 流: {}, 节点: {}, 启动状态: {}",
                proxyId, pushProxyDTO.getApp(), pushProxyDTO.getStream(), serverId, started);

            return proxyId;

        } catch (Exception e) {
            log.error("创建ZLM推流代理失败但数据库记录已保存 - ID: {}, 应用: {}, 流: {}, 节点: {}, 异常: {}",
                proxyId, pushProxyDTO.getApp(), pushProxyDTO.getStream(), serverId, e.getMessage(), e);

            // 返回ID，允许后续手动重试
            return proxyId;
        }
    }

    @Override
    public boolean updatePushProxyWithRecreation(PushProxyDTO updateDTO) {
        Assert.notNull(updateDTO, "更新信息不能为空");

        try {
            log.info("开始更新推流代理 - ID: {}, 应用: {}, 流: {}",
                updateDTO.getId(), updateDTO.getApp(), updateDTO.getStream());

            // 使用Manager层的模板方法进行更新
            boolean updated = pushProxyManager.updatePushProxy(updateDTO, "更新推流代理");

            if (updated) {
                log.info("更新推流代理成功 - ID: {}", updateDTO.getId());
            } else {
                log.warn("更新推流代理失败 - ID: {}", updateDTO.getId());
            }

            return updated;

        } catch (Exception e) {
            log.error("更新推流代理异常 - ID: {}, 错误: {}", updateDTO.getId(), e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION, "更新推流代理失败: " + e.getMessage());
        }
    }

    @Override
    public boolean updatePushProxyWithRecreation(Long id, PushProxyDTO updateDTO) {
        Assert.notNull(id, "推流代理ID不能为空");
        Assert.notNull(updateDTO, "更新信息不能为空");

        Assert.isTrue(updateDTO.getId() == null || id.equals(updateDTO.getId()), "推流代理ID与更新信息中的ID不一致");

        try {
            return id.equals(pushProxyManager.updateById(id, updateDTO));
        } catch (RuntimeException e) {
            log.error("按ID更新推流代理失败 - ID: {}, 异常类型: {}", id, e.getClass().getSimpleName());
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION);
        }
    }

    @Override
    public boolean deletePushProxyWithTermination(PushProxyDTO deleteDTO) {
        Assert.notNull(deleteDTO, "删除条件不能为空");
        if (!PushProxyManager.hasDeleteCondition(deleteDTO)) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION, "请指定有效的推流代理删除条件");
        }

        try {
            log.info("开始删除推流代理 - ID: {}, 应用: {}, 流: {}, proxyKey: {}",
                deleteDTO.getId(), deleteDTO.getApp(), deleteDTO.getStream(), deleteDTO.getProxyKey());

            // 停流会改变在线状态，多行匹配时再次按原条件查询可能选中另一行。
            PushProxyDTO selected = null;
            try {
                selected = pushProxyManager.get(deleteDTO);
                if (selected != null) {
                    stopResolvedProxy(selected);
                }
            } catch (Exception e) {
                log.warn("停止推流代理失败但继续删除数据库记录 - ID: {}, 异常类型: {}",
                    selected == null ? deleteDTO.getId() : selected.getId(), e.getClass().getSimpleName());
            }

            // 未匹配停流目标时，保留单删对 ID、代理键和应用与流的原有优先级。
            boolean deleted = selected == null
                ? pushProxyManager.deletePushProxy(deleteDTO, "删除推流代理")
                : pushProxyManager.deleteAfterStop(selected.getId());
            log.info("推流代理删除结果 - ID: {}, 已删除: {}", selected == null ? deleteDTO.getId() : selected.getId(), deleted);
            return deleted;

        } catch (Exception e) {
            log.error("删除推流代理异常 - ID: {}, 错误: {}", deleteDTO.getId(), e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION, "删除推流代理失败: " + e.getMessage());
        }
    }

    @Override
    public boolean deletePushProxyByKeyWithTermination(String proxyKey) {
        Assert.hasText(proxyKey, "代理key不能为空");

        // 构造删除条件DTO
        PushProxyDTO deleteDTO = new PushProxyDTO();
        deleteDTO.setProxyKey(proxyKey);

        return deletePushProxyWithTermination(deleteDTO);
    }

    @Override
    public boolean updatePushProxyStatus(PushProxyDTO statusDTO) {
        Assert.notNull(statusDTO, "状态更新信息不能为空");
        Assert.notNull(statusDTO.getStatus(), "状态值不能为空");

        try {
            log.info("开始更新推流代理状态 - ID: {}, 状态: {}",
                statusDTO.getId(), statusDTO.getStatus());

            boolean updated = pushProxyManager.updatePushProxy(statusDTO, "更新推流代理状态");
            if (!updated) {
                return false;
            }

            boolean actionSucceeded = statusDTO.getStatus() == 1
                ? startPushProxy(statusDTO)
                : stopPushProxy(statusDTO);
            if (actionSucceeded) {
                log.info("更新推流代理状态成功 - ID: {}, 状态: {}", statusDTO.getId(), statusDTO.getStatus());
            } else {
                log.warn("推流代理状态配置已保存，远端动作未成功 - ID: {}, 状态: {}", statusDTO.getId(), statusDTO.getStatus());
            }
            return actionSucceeded;

        } catch (Exception e) {
            log.error("更新推流代理状态异常 - ID: {}, 状态: {}, 异常类型: {}",
                statusDTO.getId(), statusDTO.getStatus(), e.getClass().getSimpleName());
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION, "更新推流代理状态失败: " + e.getMessage());
        }
    }

    @Override
    public boolean updatePushProxyStatus(Long id, Integer status) {
        Assert.notNull(id, "推流代理ID不能为空");
        Assert.notNull(status, "状态值不能为空");

        PushProxyDTO statusDTO = new PushProxyDTO();
        statusDTO.setId(id);
        statusDTO.setStatus(status);

        return updatePushProxyStatus(statusDTO);
    }

    @Override
    public boolean syncPushProxyOnlineStatus(PushProxyDTO syncDTO) {
        Assert.notNull(syncDTO, "同步推流代理信息不能为空");
        if (TransactionSynchronizationManager.isActualTransactionActive() || Thread.currentThread().isInterrupted()) {
            return false;
        }
        try {
            var target = pushProxyManager.findSyncTarget(syncDTO);
            if (target == null) {
                return false;
            }
            var proxy = target.proxy();
            if (!StringUtils.hasText(proxy.getProxyKey()) || !StringUtils.hasText(proxy.getServerId())) {
                return false;
            }
            var lookup = new MediaNodeQuery(proxy.getServerId(), null, null, true, null);
            var node = mediaNodeManager.getMediaNodeDTOByEntity(lookup);
            if (node == null || node.getId() == null || !Boolean.TRUE.equals(node.getEnabled()) || !proxy.getServerId().equals(node.getServerId())
                || !StringUtils.hasText(node.getHost()) || !StringUtils.hasText(node.getSecret())) {
                return false;
            }
            Long nodeId = node.getId();
            var ext = proxy.getExtendObj();
            String vhost = ext == null || ext.getVhost() == null ? "__defaultVhost__" : ext.getVhost();
            var request = new PushProxyState(node.getHost(), node.getSecret(), proxy.getProxyKey(),
                proxy.getApp(), proxy.getStream(), vhost, proxy.getDstUrl());
            ResultDTO<Boolean> result = zlmWrapperService.getPushProxyOnline(request);
            if (result == null || !result.isSuccess() || result.getData() == null || Thread.currentThread().isInterrupted()) {
                return false;
            }
            return pushProxyManager.confirmOnlineStatus(target, nodeId, request.host(), request.secret(), result.getData());
        } catch (RuntimeException e) {
            log.warn("推流代理状态同步失败，ID={}，异常类型={}", syncDTO.getId(), e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean syncPushProxyOnlineStatus(Long id) {
        Assert.notNull(id, "推流代理ID不能为空");
        PushProxyDTO syncDTO = new PushProxyDTO();
        syncDTO.setId(id);
        return syncPushProxyOnlineStatus(syncDTO);
    }

    @Override
    public int syncAllEnabledPushProxyStatus() {
        int confirmed = 0;
        Long cursor = null;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return 0;
        }
        while (!Thread.currentThread().isInterrupted()) {
            List<Long> ids;
            try {
                ids = pushProxyManager.nextSyncIds(cursor);
            } catch (RuntimeException e) {
                log.warn("读取推流同步批次失败，已核实={}，异常类型={}", confirmed, e.getClass().getSimpleName());
                return confirmed;
            }
            if (ids.isEmpty()) {
                break;
            }
            for (Long id : ids) {
                if (Thread.currentThread().isInterrupted()) {
                    return confirmed;
                }
                var filter = new PushProxyDTO();
                filter.setId(id);
                filter.setEnabled(1);
                filter.setStatus(1);
                if (syncPushProxyOnlineStatus(filter)) {
                    confirmed++;
                }
                cursor = id;
            }
        }
        return confirmed;
    }

    @Override
    public boolean startPushProxy(PushProxyDTO startDTO) {
        Assert.notNull(startDTO, "启动参数不能为空");

        try {
            log.info("启动推流代理 - ID: {}, 应用: {}, 流: {}",
                startDTO.getId(), startDTO.getApp(), startDTO.getStream());

            // 查询完整的推流代理信息
            PushProxyDTO fullProxyInfo = pushProxyManager.get(startDTO);
            if (fullProxyInfo == null) {
                log.error("启动推流代理失败：未找到代理信息 - ID: {}", startDTO.getId());
                return false;
            }

            // 获取节点信息
            MediaNodeDTO node = mediaNodeManager.getDTOByServerId(fullProxyInfo.getServerId());
            if (node == null || !node.getEnabled()) {
                log.error("启动推流代理失败：节点不存在或未启用 - 节点ID: {}", fullProxyInfo.getServerId());
                return false;
            }

            // 构建ZLM推流参数
            StreamPusherItem pusherItem = buildStreamPusherItem(fullProxyInfo);

            // 调用ZLM API创建推流代理
            PushProxyRequest request = PushProxyRequest.builder()
                .host(node.getHost())
                .secret(node.getSecret())
                .streamPusherItem(pusherItem)
                .build();

            ResultDTO<StreamKey> result = zlmWrapperService.addPushProxy(request);
            if (result == null || result.getData() == null) {
                log.error("启动推流代理失败：ZLM API调用失败 - {}", result != null ? result.getMessage() : "响应为空");
                return false;
            }

            // 更新代理状态和密钥
            String proxyKey = result.getData().getKey();
            pushProxyManager.updatePushProxyKey(fullProxyInfo.getId(), proxyKey, "启动推流代理");
            pushProxyManager.updatePushProxyOnlineStatus(fullProxyInfo.getId(), 1, "启动推流代理");

            log.info("启动推流代理成功 - ID: {}, proxyKey: {}", fullProxyInfo.getId(), proxyKey);
            return true;

        } catch (Exception e) {
            log.error("启动推流代理异常 - ID: {}, 错误: {}", startDTO.getId(), e.getMessage(), e);
            return false;
        }
    }

    @Override
    public boolean startPushProxy(Long id) {
        Assert.notNull(id, "推流代理ID不能为空");

        PushProxyDTO startDTO = new PushProxyDTO();
        startDTO.setId(id);

        return startPushProxy(startDTO);
    }

    @Override
    public boolean stopPushProxy(PushProxyDTO stopDTO) {
        Assert.notNull(stopDTO, "停止参数不能为空");

        try {
            log.info("停止推流代理 - ID: {}, 应用: {}, 流: {}",
                stopDTO.getId(), stopDTO.getApp(), stopDTO.getStream());

            // 查询完整的推流代理信息
            PushProxyDTO fullProxyInfo = pushProxyManager.get(stopDTO);
            if (fullProxyInfo == null) {
                log.warn("停止推流代理：未找到代理信息 - ID: {}", stopDTO.getId());
                return true; // 认为已经停止
            }

            return stopResolvedProxy(fullProxyInfo);
        } catch (Exception e) {
            log.error("停止推流代理异常 - ID: {}, 异常类型: {}", stopDTO.getId(), e.getClass().getSimpleName());
            return false;
        }
    }

    private boolean stopResolvedProxy(PushProxyDTO fullProxyInfo) {
        // 如果没有proxyKey，则认为已经停止
        if (fullProxyInfo.getProxyKey() == null || fullProxyInfo.getProxyKey().trim().isEmpty()) {
            log.info("推流代理已停止（无proxyKey） - ID: {}", fullProxyInfo.getId());
            pushProxyManager.updatePushProxyOnlineStatus(fullProxyInfo.getId(), 0, "停止推流代理");
            return true;
        }

        // 获取节点信息
        MediaNodeDTO node = mediaNodeManager.getDTOByServerId(fullProxyInfo.getServerId());
        if (node == null || !Boolean.TRUE.equals(node.getEnabled())) {
            log.warn("停止推流代理：节点不存在或未启用 - 节点ID: {}", fullProxyInfo.getServerId());
            return false;
        }

        // 调用ZLM API删除推流代理
        PushProxyDeleteRequest request = PushProxyDeleteRequest.builder()
            .host(node.getHost())
            .secret(node.getSecret())
            .proxyKey(fullProxyInfo.getProxyKey())
            .build();

        ResultDTO<StreamKey.StringDelFlag> result = zlmWrapperService.deletePushProxy(request);
        if (result == null || !result.isSuccess() || result.getData() == null) {
            log.warn("停止推流代理：未收到 ZLM 确认 - ID: {}", fullProxyInfo.getId());
            return false;
        }

        // ZLM 返回删除结果：true 表示已删除，false 表示该 key 已不存在。
        String deleted = result.getData().getFlag();
        if (!"true".equals(deleted) && !"false".equals(deleted)) {
            log.warn("停止推流代理：ZLM 删除标志无效 - ID: {}", fullProxyInfo.getId());
            return false;
        }

        pushProxyManager.updatePushProxyOnlineStatus(fullProxyInfo.getId(), 0, "停止推流代理");
        log.info("停止推流代理成功 - ID: {}", fullProxyInfo.getId());
        return true;
    }

    @Override
    public boolean stopPushProxy(Long id) {
        Assert.notNull(id, "推流代理ID不能为空");

        PushProxyDTO stopDTO = new PushProxyDTO();
        stopDTO.setId(id);

        return stopPushProxy(stopDTO);
    }

    @Override
    public boolean checkSourceStreamOnline(PushProxyDTO checkDTO) {
        Assert.notNull(checkDTO, "检查参数不能为空");
        Assert.hasText(checkDTO.getServerId(), "节点ID不能为空");
        Assert.hasText(checkDTO.getApp(), "应用名称不能为空");
        Assert.hasText(checkDTO.getStream(), "流名称不能为空");

        try {
            log.info("检查源流是否在线 - 应用: {}, 流: {}, 节点: {}",
                checkDTO.getApp(), checkDTO.getStream(), checkDTO.getServerId());

            // 获取节点信息
            MediaNodeDTO node = mediaNodeManager.getDTOByServerId(checkDTO.getServerId());
            if (node == null || !node.getEnabled()) {
                log.error("检查源流在线状态失败：节点不存在或未启用 - 节点ID: {}", checkDTO.getServerId());
                return false;
            }

            // 构建查询请求
            MediaReq mediaReq = new MediaReq();
            mediaReq.setApp(checkDTO.getApp());
            mediaReq.setStream(checkDTO.getStream());

            MediaOnlineRequest request = new MediaOnlineRequest();
            request.setHost(node.getHost());
            request.setSecret(node.getSecret());
            request.setMediaReq(mediaReq);

            // 调用ZLM API检查在线状态
            ResultDTO<MediaOnlineStatus> result = zlmWrapperService.isSourceStreamOnline(request);
            if (result == null || result.getData() == null) {
                log.warn("检查源流在线状态失败：ZLM API调用失败 - {}", result != null ? result.getMessage() : "响应为空");
                return false;
            }

            MediaOnlineStatus status = result.getData();
            boolean isOnline = status.getOnline() != null && status.getOnline();

            log.info("源流在线状态 - 应用: {}, 流: {}, 在线: {}",
                checkDTO.getApp(), checkDTO.getStream(), isOnline);

            return isOnline;

        } catch (Exception e) {
            log.error("检查源流在线状态异常 - 应用: {}, 流: {}, 错误: {}",
                checkDTO.getApp(), checkDTO.getStream(), e.getMessage(), e);
            return false;
        }
    }

    /**
     * 构建ZLM推流参数
     *
     * @param pushProxyDTO 推流代理信息
     * @return ZLM推流参数
     */
    private StreamPusherItem buildStreamPusherItem(PushProxyDTO pushProxyDTO) {
        // 获取扩展配置
        PushProxyDTO.ExtendObj extendObj = pushProxyDTO.getExtendObj();
        if (extendObj == null) {
            extendObj = new PushProxyDTO.ExtendObj();
        }

        // 构建推流参数
        StreamPusherItem pusherItem = new StreamPusherItem(
            extendObj.getVhost() != null ? extendObj.getVhost() : "__defaultVhost__",
            pushProxyDTO.getSchema() != null ? pushProxyDTO.getSchema() : "rtmp",
            pushProxyDTO.getApp(),
            pushProxyDTO.getStream(),
            pushProxyDTO.getDstUrl());

        // 设置可选参数
        if (extendObj.getRetryCount() != null) {
            pusherItem.setRetryCount(extendObj.getRetryCount());
        }
        if (extendObj.getRtpType() != null) {
            pusherItem.setRtpType(extendObj.getRtpType());
        }
        if (extendObj.getTimeoutSec() != null) {
            pusherItem.setTimeoutSec(extendObj.getTimeoutSec());
        }

        return pusherItem;
    }

    @Override
    public boolean checkSourceStreamOnline(String serverId, String app, String stream) {
        Assert.hasText(serverId, "节点ID不能为空");
        Assert.hasText(app, "应用名称不能为空");
        Assert.hasText(stream, "流名称不能为空");

        PushProxyDTO checkDTO = new PushProxyDTO();
        checkDTO.setServerId(serverId);
        checkDTO.setApp(app);
        checkDTO.setStream(stream);

        return checkSourceStreamOnline(checkDTO);
    }
}
