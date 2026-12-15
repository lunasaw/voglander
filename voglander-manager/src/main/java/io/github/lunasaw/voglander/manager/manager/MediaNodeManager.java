package io.github.lunasaw.voglander.manager.manager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.commons.lang3.BooleanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.OrderItem;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.client.domain.media.MediaNodeCriteria;
import io.github.lunasaw.voglander.manager.assembler.MediaNodeAssembler;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction.FillWindow;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import lombok.extern.slf4j.Slf4j;

/**
 * 流媒体节点管理器
 * 负责处理流媒体节点相关的复杂业务逻辑
 *
 * <p>
 * 架构设计：
 * </p>
 * <ul>
 * <li>统一修改入口：{@link #updateMediaNodeInternal(MediaNodeDO, String)} - 所有修改操作的核心方法</li>
 * <li>统一删除入口：{@link #deleteMediaNodeInternal(Long, String)} - 所有删除操作的核心方法</li>
 * <li>统一缓存管理：{@link #clearNodeCache(Long, String, String)} - 统一的缓存清理逻辑</li>
 * </ul>
 *
 * <p>
 * 优势：
 * </p>
 * <ul>
 * <li>缓存一致性：所有修改和删除操作都通过统一入口，确保缓存清理的一致性</li>
 * <li>日志规范：统一的日志记录格式和内容</li>
 * <li>异常处理：统一的数据校验和异常处理逻辑</li>
 * <li>维护便捷：业务逻辑变更只需修改核心方法</li>
 * </ul>
 *
 * @author luna
 * @since 2025-01-23
 */
@Slf4j
@Component
public class MediaNodeManager {

    /** A rejected selector must be distinct from a valid query that matched zero rows. */
    public static final int MISSING_DELETE_CONDITION = -1;

    @Autowired
    private MediaNodeService   mediaNodeService;

    @Autowired
    private MediaNodeAssembler mediaNodeAssembler;

    @Autowired
    private CacheManager       cacheManager;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    private DelayedCacheEviction delayedEviction;

    private DelayedCacheEviction eviction() {
        if (delayedEviction == null && stringRedisTemplate != null) {
            delayedEviction = new DelayedCacheEviction(stringRedisTemplate, cacheManager);
        }
        return delayedEviction;
    }

    private void clearNodeCacheAfterCommit(Long nodeId, String oldServerId, String newServerId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            clearNodeCache(nodeId, oldServerId, newServerId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    clearNodeCache(nodeId, oldServerId, newServerId);
                } catch (RuntimeException e) {
                    log.warn("节点已提交，缓存失效失败: id={}", nodeId, e);
                }
            }
        });
    }

    private void clearCreatedNodeCache(MediaNodeDO node) {
        try {
            clearNodeCacheAfterCommit(node.getId(), null, node.getServerId());
        } catch (RuntimeException e) {
            log.warn("新建节点缓存失效失败: id={}", node.getId(), e);
        }
    }

    private void clearNodeCache(Long nodeId, String oldServerId, String newServerId) {
        if (cacheManager == null) {
            return;
        }
        List<Object> keys = new ArrayList<>(3);
        if (nodeId != null) {
            keys.add(nodeId);
        }
        if (oldServerId != null) {
            keys.add("unique:" + oldServerId);
        }
        if (newServerId != null && !newServerId.equals(oldServerId)) {
            keys.add("unique:" + newServerId);
        }

        // 单键超时不能阻断本键的延迟重试和其他键的清理。全部尝试后保留原有异常语义。
        RuntimeException failure = null;
        for (Object key : keys) {
            try {
                Cache cache = cacheManager.getCache("mediaNode");
                if (cache != null) {
                    cache.evict(key);
                }
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            } finally {
                scheduleEvict("mediaNode", key.toString());
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void scheduleEvict(String cacheName, String key) {
        DelayedCacheEviction e = eviction();
        if (e != null) {
            e.scheduleEvict(cacheName, key);
        }
    }

    /**
     * 创建流媒体节点
     *
     * @param mediaNodeDTO 节点信息
     * @return 节点ID
     */
    public Long createMediaNode(MediaNodeDTO mediaNodeDTO) {
        Assert.notNull(mediaNodeDTO, "节点信息不能为空");
        Assert.hasText(mediaNodeDTO.getServerId(), "节点ID不能为空");
        Assert.hasText(mediaNodeDTO.getHost(), "节点地址不能为空");

        // 检查节点ID是否已存在
        MediaNodeDO existingNode = getByServerId(mediaNodeDTO.getServerId());
        Assert.isNull(existingNode, "节点ID已存在: " + mediaNodeDTO.getServerId());

        // 设置默认值
        if (mediaNodeDTO.getEnabled() == null) {
            mediaNodeDTO.setEnabled(true);
        }
        if (mediaNodeDTO.getHookEnabled() == null) {
            mediaNodeDTO.setHookEnabled(true);
        }
        if (mediaNodeDTO.getWeight() == null) {
            mediaNodeDTO.setWeight(0);
        }
        if (mediaNodeDTO.getStatus() == null) {
            mediaNodeDTO.setStatus(0); // 默认离线
        }

        MediaNodeDO mediaNodeDO = mediaNodeAssembler.toMediaNodeDO(mediaNodeDTO);
        mediaNodeDO.setCreateTime(LocalDateTime.now());
        mediaNodeDO.setUpdateTime(LocalDateTime.now());

        boolean saved = mediaNodeService.save(mediaNodeDO);
        Assert.isTrue(saved, "节点创建失败");
        clearCreatedNodeCache(mediaNodeDO);

        log.info("成功创建流媒体节点，节点ID: {}, 数据库ID: {}", mediaNodeDTO.getServerId(), mediaNodeDO.getId());
        return mediaNodeDO.getId();
    }

    /**
     * 批量创建流媒体节点
     *
     * @param mediaNodeDTOList 节点信息列表
     * @return 成功创建的数量
     */
    public int batchCreateMediaNode(List<MediaNodeDTO> mediaNodeDTOList) {
        if (mediaNodeDTOList == null || mediaNodeDTOList.isEmpty()) {
            return 0;
        }

        int successCount = 0;
        for (MediaNodeDTO dto : mediaNodeDTOList) {
            try {
                createMediaNode(dto);
                successCount++;
            } catch (Exception e) {
                log.error("批量创建节点失败，节点ID: {}, 错误: {}", dto.getServerId(), e.getMessage());
            }
        }

        log.info("批量创建流媒体节点完成，成功: {}, 总数: {}", successCount, mediaNodeDTOList.size());
        return successCount;
    }

    /**
     * 核心更新方法 - 所有修改操作的统一入口
     * 负责统一的缓存清理、日志记录和数据校验
     *
     * @param mediaNodeDO 要更新的节点数据
     * @param operationType 操作类型描述
     * @return 节点ID
     */
    private Long updateMediaNodeInternal(MediaNodeDO mediaNodeDO, String operationType) {
        Assert.notNull(mediaNodeDO, "节点信息不能为空");
        Assert.notNull(mediaNodeDO.getId(), "节点数据库ID不能为空");

        MediaNodeDO existingNode = getById(mediaNodeDO.getId());
        Assert.notNull(existingNode, "节点不存在，ID: " + mediaNodeDO.getId());

        // 设置更新时间
        mediaNodeDO.setUpdateTime(LocalDateTime.now());

        // 执行更新
        boolean updated = mediaNodeService.updateById(mediaNodeDO);
        Assert.isTrue(updated, "节点更新失败");

        // 统一清除缓存
        clearNodeCacheAfterCommit(mediaNodeDO.getId(), existingNode.getServerId(), mediaNodeDO.getServerId());

        log.info("成功{}流媒体节点，节点ID: {}, 数据库ID: {}", operationType,
            mediaNodeDO.getServerId() != null ? mediaNodeDO.getServerId() : existingNode.getServerId(),
            mediaNodeDO.getId());

        return mediaNodeDO.getId();
    }

    /**
     * 更新流媒体节点
     *
     * @param mediaNodeDTO 节点信息
     * @return 节点ID
     */
    public Long updateMediaNode(MediaNodeDTO mediaNodeDTO) {
        Assert.notNull(mediaNodeDTO, "节点信息不能为空");
        MediaNodeDO mediaNodeDO = mediaNodeAssembler.toMediaNodeDO(mediaNodeDTO);
        return updateMediaNodeInternal(mediaNodeDO, "更新");
    }

    /**
     * 批量更新流媒体节点
     *
     * @param mediaNodeDTOList 节点信息列表
     * @return 成功更新的数量
     */
    public int batchUpdateMediaNode(List<MediaNodeDTO> mediaNodeDTOList) {
        if (mediaNodeDTOList == null || mediaNodeDTOList.isEmpty()) {
            return 0;
        }

        int successCount = 0;
        for (MediaNodeDTO dto : mediaNodeDTOList) {
            try {
                MediaNodeDO mediaNodeDO = mediaNodeAssembler.toMediaNodeDO(dto);
                updateMediaNodeInternal(mediaNodeDO, "批量更新");
                successCount++;
            } catch (Exception e) {
                log.error("批量更新节点失败，节点ID: {}, 错误: {}", dto.getServerId(), e.getMessage());
            }
        }

        log.info("批量更新流媒体节点完成，成功: {}, 总数: {}", successCount, mediaNodeDTOList.size());
        return successCount;
    }

    MediaNodeDO getByServerId(String serverId) {
        return serverId == null || serverId.trim().isEmpty() ? null : mediaNodeService.findByServerId(serverId);
    }

    MediaNodeDO getById(Long id) {
        return id == null ? null : mediaNodeService.getById(id);
    }

    /**
     * 分页查询节点
     *
     * @param page 页码
     * @param size 每页大小
     * @param query 查询条件
     * @return 分页结果
     */
    public Page<MediaNodeDTO> pageQuery(int page, int size, MediaNodeDTO query) {
        return queryNodePage(page, size, pageFilter(query));
    }

    Page<MediaNodeDTO> queryNodePage(int page, int size, Wrapper<MediaNodeDO> query) {
        Page<MediaNodeDO> pageParam = new Page<>(page, size);
        pageParam.addOrder(OrderItem.asc("id"));
        Page<MediaNodeDO> pageResult = mediaNodeService.page(pageParam, query);

        Page<MediaNodeDTO> dtoPage = new Page<>(page, size);
        dtoPage.setTotal(pageResult.getTotal());
        dtoPage.setCurrent(pageResult.getCurrent());
        dtoPage.setSize(pageResult.getSize());
        dtoPage.setPages(pageResult.getPages());

        List<MediaNodeDTO> dtoList = mediaNodeAssembler.toMediaNodeDTOList(pageResult.getRecords());
        dtoPage.setRecords(dtoList);

        return dtoPage;
    }

    // 分页按全部字段等值匹配，空串也是条件。不能复用仅支持五个字段的单查或列表谓词。
    private static LambdaQueryWrapper<MediaNodeDO> pageFilter(MediaNodeDTO node) {
        var filter = new LambdaQueryWrapper<MediaNodeDO>();
        if (node == null) {
            return filter;
        }
        return filter.eq(node.getId() != null, MediaNodeDO::getId, node.getId())
            .eq(node.getCreateTime() != null, MediaNodeDO::getCreateTime, node.getCreateTime())
            .eq(node.getUpdateTime() != null, MediaNodeDO::getUpdateTime, node.getUpdateTime())
            .eq(node.getServerId() != null, MediaNodeDO::getServerId, node.getServerId())
            .eq(node.getName() != null, MediaNodeDO::getName, node.getName())
            .eq(node.getHost() != null, MediaNodeDO::getHost, node.getHost())
            .eq(node.getSecret() != null, MediaNodeDO::getSecret, node.getSecret())
            .eq(node.getEnabled() != null, MediaNodeDO::getEnabled, pageFlag(node.getEnabled()))
            .eq(node.getHookEnabled() != null, MediaNodeDO::getHookEnabled, pageFlag(node.getHookEnabled()))
            .eq(node.getWeight() != null, MediaNodeDO::getWeight, node.getWeight())
            .eq(node.getKeepalive() != null, MediaNodeDO::getKeepalive, node.getKeepalive())
            .eq(node.getStatus() != null, MediaNodeDO::getStatus, node.getStatus())
            .eq(node.getDescription() != null, MediaNodeDO::getDescription, node.getDescription())
            .eq(node.getExtend() != null, MediaNodeDO::getExtend, node.getExtend());
    }

    // 显式条件不经过字段 TypeHandler，沿用 NumericBooleanTypeHandler 的 JDBC setShort 绑定。
    private static Short pageFlag(Boolean flag) {
        return flag == null ? null : (short) (flag ? 1 : 0);
    }

    /**
     * 简单分页查询
     *
     * @param page 页码
     * @param size 每页大小
     * @return 分页结果
     */
    public Page<MediaNodeDTO> pageQuerySimple(int page, int size) {
        return pageQuery(page, size, null);
    }

    /**
     * 根据节点ID获取节点DTO（通过缓存的DO对象转换）
     *
     * @param serverId 节点ID
     * @return MediaNodeDTO
     */
    public MediaNodeDTO getDTOByServerId(String serverId) {
        if (serverId == null || serverId.trim().isEmpty()) {
            return mediaNodeAssembler.toMediaNodeDTO(null);
        }
        MediaNodeDO node = readNode("unique:" + serverId, () -> getByServerId(serverId),
            fill -> mediaNodeService.findCachedByServerId(serverId, fill));
        return mediaNodeAssembler.toMediaNodeDTO(node);
    }

    /**
     * 根据数据库ID获取节点DTO（通过缓存的DO对象转换）
     *
     * @param id 数据库主键ID
     * @return MediaNodeDTO
     */
    public MediaNodeDTO getMediaNodeDTOById(Long id) {
        if (id == null) {
            return mediaNodeAssembler.toMediaNodeDTO(null);
        }
        MediaNodeDO node = readNode(id, () -> getById(id), fill -> mediaNodeService.findCachedById(id, fill));
        return mediaNodeAssembler.toMediaNodeDTO(node);
    }

    private MediaNodeDO readNode(Object key, Supplier<MediaNodeDO> query,
                                 Function<FillWindow<MediaNodeDO>, MediaNodeDO> cached) {
        if (cacheManager == null || TransactionSynchronizationManager.isActualTransactionActive()) {
            return query.get();
        }
        Cache cache = null;
        var fill = new FillWindow<MediaNodeDO>();
        try {
            // 固定缓存列表可能没有 mediaNode 区域。
            cache = cacheManager.getCache("mediaNode");
            if (cache != null) {
                return cached.apply(fill);
            }
        } catch (RedisConnectionFailureException | RedisSystemException | SerializationException | QueryTimeoutException e) {
            if (fill.queryFailed()) {
                throw e;
            }
            if (fill.selected() != null) {
                log.warn("节点缓存回填失败，返回已查询结果: key={}", key, e);
                return fill.selected();
            }
            log.warn("节点缓存读取失败，回查数据库: key={}", key, e);
        } finally {
            // 序列化或 Redis 写入本身也可能跨过第二次删除。
            if (cache != null && fill.isLateWrite()) {
                evictLateWrite(cache, key);
            }
        }
        return query.get();
    }

    private void evictLateWrite(Cache cache, Object key) {
        try {
            cache.evict(key);
        } catch (RuntimeException e) {
            log.warn("节点迟到回填清理失败: key={}", key, e);
            scheduleEvict("mediaNode", key.toString());
        }
    }

    /** Wrapper 的显式条件不经过实体字段的 TypeHandler，需按数值列绑定 0/1。 */
    private static LambdaQueryWrapper<MediaNodeDO> enabledQuery(Boolean enabled) {
        return new LambdaQueryWrapper<MediaNodeDO>()
            .eq(enabled != null, MediaNodeDO::getEnabled, BooleanUtils.toIntegerObject(enabled));
    }

    private static LambdaQueryWrapper<MediaNodeDO> exactQuery(MediaNodeCriteria node) {
        return enabledQuery(node.getEnabled())
            .eq(node.getServerId() != null, MediaNodeDO::getServerId, node.getServerId())
            .eq(node.getName() != null, MediaNodeDO::getName, node.getName())
            .eq(node.getHost() != null, MediaNodeDO::getHost, node.getHost())
            .eq(node.getStatus() != null, MediaNodeDO::getStatus, node.getStatus());
    }

    /**
     * 根据实体条件获取单个节点DTO
     *
     * @param mediaNode 查询条件
     * @return MediaNodeDTO
     */
    public MediaNodeDTO getMediaNodeDTOByEntity(MediaNodeCriteria mediaNode) {
        MediaNodeDO mediaNodeDO = mediaNodeService.getOne(exactQuery(mediaNode));
        return mediaNodeAssembler.toMediaNodeDTO(mediaNodeDO);
    }

    /**
     * 根据条件查询节点DTO列表
     *
     * @param mediaNode 查询条件
     * @return MediaNodeDTO列表
     */
    public List<MediaNodeDTO> listMediaNodeDTO(MediaNodeCriteria mediaNode) {
        LambdaQueryWrapper<MediaNodeDO> query = enabledQuery(mediaNode.getEnabled())
            .eq(mediaNode.getServerId() != null, MediaNodeDO::getServerId, mediaNode.getServerId())
            .like(mediaNode.getName() != null, MediaNodeDO::getName, mediaNode.getName())
            .like(mediaNode.getHost() != null, MediaNodeDO::getHost, mediaNode.getHost())
            .eq(mediaNode.getStatus() != null, MediaNodeDO::getStatus, mediaNode.getStatus());

        List<MediaNodeDO> mediaNodeDOList = mediaNodeService.list(query);
        return mediaNodeAssembler.toMediaNodeDTOList(mediaNodeDOList);
    }

    /**
     * 更新节点在线状态
     *
     * @param serverId 节点ID
     * @param status 状态 1在线 0离线
     * @param keepalive 心跳时间戳
     */
    public void updateNodeStatus(String serverId, Integer status, Long keepalive) {
        MediaNodeDO node = getByServerId(serverId);
        if (node != null) {
            MediaNodeDO updateNode = new MediaNodeDO();
            updateNode.setId(node.getId());
            updateNode.setStatus(status);
            updateNode.setKeepalive(keepalive);

            updateMediaNodeInternal(updateNode, "更新状态");
            log.info("更新节点状态，节点ID: {}, 状态: {}", serverId, status);
        }
    }

    /**
     * 获取所有启用的节点
     *
     * @return 启用的节点列表
     */
    public List<MediaNodeDTO> getEnabledNodes() {
        LambdaQueryWrapper<MediaNodeDO> query = enabledQuery(true)
            .orderByDesc(MediaNodeDO::getWeight).orderByAsc(MediaNodeDO::getCreateTime);

        List<MediaNodeDO> mediaNodeDOList = mediaNodeService.list(query);
        return mediaNodeAssembler.toMediaNodeDTOList(mediaNodeDOList);
    }

    /**
     * 获取所有在线的节点
     *
     * @return 在线的节点列表
     */
    public List<MediaNodeDTO> getOnlineNodes() {
        LambdaQueryWrapper<MediaNodeDO> query = enabledQuery(true)
            .eq(MediaNodeDO::getStatus, 1)
            .orderByDesc(MediaNodeDO::getWeight).orderByAsc(MediaNodeDO::getCreateTime);

        List<MediaNodeDO> mediaNodeDOList = mediaNodeService.list(query);
        return mediaNodeAssembler.toMediaNodeDTOList(mediaNodeDOList);
    }

    /**
     * 核心删除方法 - 所有删除操作的统一入口
     * 负责统一的缓存清理、日志记录和数据校验
     *
     * @param id 数据库主键ID
     * @param operationType 操作类型描述
     * @return 是否删除成功
     */
    private boolean deleteMediaNodeInternal(Long id, String operationType) {
        Assert.notNull(id, "节点ID不能为空");

        MediaNodeDO existingNode = getById(id);
        Assert.notNull(existingNode, "节点不存在，ID: " + id);

        boolean removed = mediaNodeService.removeById(id);
        Assert.isTrue(removed, "节点删除失败");

        // 统一清除缓存
        clearNodeCacheAfterCommit(id, existingNode.getServerId(), null);

        log.info("成功{}流媒体节点，节点ID: {}, 数据库ID: {}", operationType, existingNode.getServerId(), id);
        return true;
    }

    /**
     * 根据数据库ID删除节点
     *
     * @param id 数据库主键ID
     * @return 是否删除成功
     */
    public boolean deleteMediaNodeById(Long id) {
        return deleteMediaNodeInternal(id, "删除");
    }

    /**
     * 根据节点服务ID删除节点
     *
     * @param serverId 节点服务ID
     * @return 是否删除成功
     */
    public boolean deleteMediaNodeByServerId(String serverId) {
        Assert.hasText(serverId, "节点服务ID不能为空");

        MediaNodeDO existingNode = getByServerId(serverId);
        Assert.notNull(existingNode, "节点不存在，服务ID: " + serverId);

        return deleteMediaNodeInternal(existingNode.getId(), "按服务ID删除");
    }

    /**
     * 批量删除节点 - 使用统一删除逻辑保证缓存一致性
     *
     * @param ids 数据库主键ID列表
     * @return 成功删除的数量
     */
    public int batchDeleteMediaNode(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }

        int successCount = 0;
        for (Long id : ids) {
            try {
                deleteMediaNodeInternal(id, "批量删除");
                successCount++;
            } catch (Exception e) {
                log.error("批量删除节点失败，数据库ID: {}, 错误: {}", id, e.getMessage());
            }
        }

        log.info("批量删除流媒体节点完成，成功删除: {} 个节点，总计: {} 个", successCount, ids.size());
        return successCount;
    }

    /**
     * 根据条件删除节点 - 使用统一删除逻辑保证缓存一致性
     *
     * @param mediaNode 删除条件
     * @return 成功删除的数量，无有效条件时返回 {@link #MISSING_DELETE_CONDITION}
     */
    public int deleteMediaNodeByCondition(MediaNodeCriteria mediaNode) {
        LambdaQueryWrapper<MediaNodeDO> query = exactQuery(mediaNode);
        if (query.isEmptyOfWhere()) {
            return MISSING_DELETE_CONDITION;
        }
        List<MediaNodeDO> nodesToDelete = mediaNodeService.list(query);

        int successCount = 0;
        for (MediaNodeDO node : nodesToDelete) {
            try {
                deleteMediaNodeInternal(node.getId(), "按条件删除");
                successCount++;
            } catch (Exception e) {
                log.error("按条件删除节点失败，节点ID: {}, 数据库ID: {}, 错误: {}",
                    node.getServerId(), node.getId(), e.getMessage());
            }
        }

        log.info("按条件删除流媒体节点完成，成功删除: {} 个节点，总计: {} 个", successCount, nodesToDelete.size());
        return successCount;
    }

    /**
     * 保存或更新节点状态（用于Hook回调）
     * 如果节点不存在则创建，存在则更新状态和心跳时间
     *
     * @param serverId 节点服务ID
     * @param apiSecret 密钥
     * @param keepalive 心跳时间戳
     * @param host 节点地址（可选，仅在创建时使用）
     * @param name 节点名称（可选，仅在创建时使用）
     * @return 节点数据库ID
     */
    public Long saveOrUpdateNodeStatus(String serverId, String apiSecret, Long keepalive, String host, String name) {
        Assert.hasText(serverId, "节点服务ID不能为空");

        MediaNodeDO existingNode = getByServerId(serverId);
        LocalDateTime now = LocalDateTime.now();

        if (existingNode != null) {
            // 节点已存在，更新状态和心跳时间
            MediaNodeDO updateNode = new MediaNodeDO();
            updateNode.setId(existingNode.getId());
            updateNode.setStatus(1);
            updateNode.setKeepalive(keepalive != null ? keepalive : System.currentTimeMillis());

            updateMediaNodeInternal(updateNode, "Hook更新状态");
            log.info("更新现有节点状态，节点ID: {}, 心跳: {}", serverId, updateNode.getKeepalive());
            return existingNode.getId();
        } else {
            // 节点不存在，创建新节点
            MediaNodeDO newNode = new MediaNodeDO();
            newNode.setServerId(serverId);
            newNode.setName(name != null ? name : serverId);
            newNode.setHost(host);
            newNode.setSecret(apiSecret);
            newNode.setEnabled(true);
            newNode.setHookEnabled(true);
            newNode.setWeight(0);
            newNode.setStatus(1);
            newNode.setKeepalive(keepalive != null ? keepalive : System.currentTimeMillis() / 1000);
            newNode.setDescription("通过ZLM Hook自动创建");
            newNode.setCreateTime(now);
            newNode.setUpdateTime(now);

            try {
                boolean saved = mediaNodeService.save(newNode);
                Assert.isTrue(saved, "创建节点失败");
                clearCreatedNodeCache(newNode);
                log.info("创建新节点，节点ID: {}, host: {}, 心跳: {}", serverId, host, newNode.getKeepalive());
                return newNode.getId();
            } catch (Exception e) {
                // 捕获 UNIQUE 冲突（跨节点并发），转更新兜底
                Throwable cause = e;
                boolean isDuplicate = false;
                while (cause != null && !isDuplicate) {
                    if (cause instanceof DuplicateKeyException) {
                        isDuplicate = true;
                    } else {
                        String msg = cause.getMessage();
                        if (msg != null && (msg.contains("UNIQUE constraint failed") || msg.contains("Duplicate entry"))) {
                            isDuplicate = true;
                        }
                    }
                    cause = cause.getCause();
                }
                if (isDuplicate) {
                    log.warn("节点并发创建命中 UNIQUE，转更新兜底 - serverId={}", serverId);
                    existingNode = getByServerId(serverId);
                    if (existingNode != null) {
                        MediaNodeDO updateNode = new MediaNodeDO();
                        updateNode.setId(existingNode.getId());
                        updateNode.setStatus(1);
                        updateNode.setKeepalive(keepalive != null ? keepalive : System.currentTimeMillis());
                        updateMediaNodeInternal(updateNode, "Hook更新状态");
                        return existingNode.getId();
                    }
                }
                throw e;
            }
        }
    }

    /**
     * 更新节点离线状态
     *
     * @param serverId 节点服务ID
     */
    public void updateNodeOffline(String serverId) {
        MediaNodeDO node = getByServerId(serverId);
        if (node != null) {
            MediaNodeDO updateNode = new MediaNodeDO();
            updateNode.setId(node.getId());
            updateNode.setStatus(0); // 离线

            updateMediaNodeInternal(updateNode, "更新离线状态");
            log.info("更新节点离线状态，节点ID: {}", serverId);
        }
    }

    /**
     * 获取所有启用且在线的节点
     *
     * @return 可用节点列表
     */
    public List<MediaNodeDTO> getEnabledAndOnlineNodes() {
        log.debug("开始查询启用且在线的节点");

        LambdaQueryWrapper<MediaNodeDO> queryWrapper = enabledQuery(true)
            .eq(MediaNodeDO::getStatus, 1)
            .orderByDesc(MediaNodeDO::getWeight);

        List<MediaNodeDO> nodeList = mediaNodeService.list(queryWrapper);

        if (nodeList == null || nodeList.isEmpty()) {
            log.warn("没有找到启用且在线的节点");
            return new ArrayList<>();
        }

        List<MediaNodeDTO> result = new ArrayList<>();
        for (MediaNodeDO node : nodeList) {
            try {
                MediaNodeDTO dto = mediaNodeAssembler.toMediaNodeDTO(node);
                result.add(dto);
            } catch (Exception e) {
                log.warn("转换节点DTO失败，跳过节点 - ID: {}, 错误: {}", node.getId(), e.getMessage());
            }
        }

        log.debug("查询启用且在线的节点完成，数量: {}", result.size());
        return result;
    }

}