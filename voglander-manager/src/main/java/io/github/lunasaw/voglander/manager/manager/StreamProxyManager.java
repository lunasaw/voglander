package io.github.lunasaw.voglander.manager.manager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import io.github.lunasaw.voglander.repository.mapper.StreamProxyMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.manager.assembler.StreamProxyAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;
import io.github.lunasaw.voglander.manager.service.StreamProxyService;
import io.github.lunasaw.voglander.repository.entity.StreamProxyDO;
import lombok.extern.slf4j.Slf4j;

/**
 * 拉流代理管理器
 * 负责处理拉流代理相关的复杂业务逻辑
 *
 * <p>
 * 架构设计：基于标准模板方法的高度复用设计
 * </p>
 * <ul>
 * <li>核心CRUD模板：{@link #add(StreamProxyDTO)} - 标准新增模板</li>
 * <li>智能更新模板：{@link #update(StreamProxyDTO)} - 支持ID和业务键的更新策略</li>
 * <li>智能更新模板：{@link #update(StreamProxyDTO,StreamProxyDTO)} - 支持ID和业务键的更新策略</li>
 * <li>类型安全查询：{@link #get(StreamProxyDTO)} - 基于LambdaQueryWrapper的查询模板</li>
 * <li>删除操作模板：{@link #deleteOne(StreamProxyDTO)} - 单条删除和批量删除模板</li>
 * <li>分页查询模板：{@link #getPage(StreamProxyDTO, int, int)} - 标准分页模板</li>
 * <li>统一缓存管理：{@link #clearCache(Long, String, String)} - 统一的缓存清理逻辑</li>
 * </ul>
 *
 * <p>
 * 模板扩展示例：
 * </p>
 * <ul>
 * <li>操作日志模板：{@link #updateStreamProxy(StreamProxyDTO, String)} - 带操作日志的业务方法模板</li>
 * <li>通用日志包装器：{@link #executeWithOperationLogging} - 统一操作日志记录模板</li>
 * </ul>
 *
 * <p>
 * 设计优势：
 * </p>
 * <ul>
 * <li>高度复用：所有CRUD操作基于统一模板方法，代码复用率>90%</li>
 * <li>缓存一致性：所有修改和删除操作都通过统一入口，确保缓存清理的一致性</li>
 * <li>类型安全：使用LambdaQueryWrapper和DTO接口，确保编译时类型检查</li>
 * <li>易于扩展：新功能可直接基于模板方法实现，支持操作日志等增强功能</li>
 * <li>维护简便：核心逻辑集中在模板方法中，业务变更影响面小</li>
 * </ul>
 *
 * <p>
 * Manager层设计规范：
 * </p>
 * <ul>
 * <li>对外接口：所有公开方法参数和返回值均使用DTO类型</li>
 * <li>内部实现：通过Assembler进行DTO和DO之间的转换</li>
 * <li>查询策略：智能查询策略（ID优先，业务键备用）</li>
 * <li>异常处理：统一异常处理和日志记录格式</li>
 * </ul>
 *
 * @author luna
 * @since 2025-01-23
 */
@Slf4j
@Component
public class StreamProxyManager {

    private static final String CACHE_NAME = "streamProxy";

    @Autowired
    private StreamProxyService   streamProxyService;

    @Autowired
    private StreamProxyAssembler streamProxyAssembler;

    @Autowired
    private CacheManager         cacheManager;

    @Autowired(required = false)
    private StringRedisTemplate  stringRedisTemplate;

    private DelayedCacheEviction delayedEviction;

    private DelayedCacheEviction eviction() {
        if (delayedEviction == null && stringRedisTemplate != null) {
            delayedEviction = new DelayedCacheEviction(stringRedisTemplate, cacheManager);
        }
        return delayedEviction;
    }

    /** 无事务时写成功即失效。外层事务只在提交后清缓存并安排延迟双删。 */
    private void clearCache(Long id, String oldKey, String newKey) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            evictKeys(id, oldKey, newKey);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                evictKeys(id, oldKey, newKey);
            }
        });
    }

    private void evictKeys(Long id, String oldKey, String newKey) {
        if (id != null) {
            evictKey(id, id);
        }
        if (oldKey != null) {
            evictKey(id, "key:" + oldKey);
        }
        if (newKey != null && !newKey.equals(oldKey)) {
            evictKey(id, "key:" + newKey);
        }
    }

    private void evictKey(Long id, Object key) {
        try {
            Cache cache = cacheManager.getCache(CACHE_NAME);
            if (cache != null) {
                cache.evict(key);
            }
        } catch (RuntimeException e) {
            log.warn("拉流代理缓存失效失败，ID={}，异常类型={}", id, e.getClass().getSimpleName());
        }
        // 即时失效失败时仍要安排本键重试，且不能阻断其余键。
        try {
            DelayedCacheEviction delayed = eviction();
            if (delayed != null) {
                delayed.scheduleEvict(CACHE_NAME, key.toString());
            }
        } catch (RuntimeException e) {
            log.warn("拉流代理延迟失效调度失败，ID={}，异常类型={}", id, e.getClass().getSimpleName());
        }
    }

    /**
     * 模板方法：通用操作日志记录包装器
     * 统一的操作日志记录模板：记录操作开始 -> 执行业务逻辑 -> 记录操作结果
     * 所有需要记录用户操作日志的方法都应使用此模板实现
     *
     * @param streamProxyDTO 操作的代理信息
     * @param operationDesc 操作描述
     * @param operation 具体的业务操作函数
     * @param <T> 操作返回值类型
     * @return 操作执行结果
     */
    private <T> T executeWithOperationLogging(StreamProxyDTO streamProxyDTO, String operationDesc,
        java.util.function.Supplier<T> operation) {
        try {
            // 操作日志：记录操作开始
            log.info("开始{} - 代理信息: ID={}, app={}, stream={}",
                operationDesc,
                streamProxyDTO.getId(),
                streamProxyDTO.getApp(),
                streamProxyDTO.getStream());

            // 执行核心业务逻辑
            T result = operation.get();

            // 操作日志：记录操作成功结果
            log.info("完成{} - 操作成功，代理信息: ID={}, app={}, stream={}",
                operationDesc,
                streamProxyDTO.getId(),
                streamProxyDTO.getApp(),
                streamProxyDTO.getStream());

            return result;

        } catch (Exception e) {
            // 操作日志：记录操作失败
            log.error("{}失败 - 代理信息: ID={}, app={}, stream={}, 错误: {}",
                operationDesc,
                streamProxyDTO.getId(),
                streamProxyDTO.getApp(),
                streamProxyDTO.getStream(),
                e.getMessage(), e);

            // 重新抛出异常，保持原有的异常处理逻辑
            throw e;
        }
    }

    /**
     * 模板方法：新增数据
     * 标准的数据新增流程：校验参数 -> 转换DO -> 插入数据库 -> 返回ID
     *
     * @param streamProxyDTO 数据传输对象
     * @return 新增记录的ID
     * @throws IllegalArgumentException 当必要参数为空时
     * @throws RuntimeException 当数据库操作失败时
     */
    public Long add(StreamProxyDTO streamProxyDTO) {
        // 校验DB not null 参数
        Assert.notNull(streamProxyDTO, "代理信息不能为空");
        Assert.hasText(streamProxyDTO.getApp(), "应用名称不能为空");
        Assert.hasText(streamProxyDTO.getStream(), "流ID不能为空");
        Assert.hasText(streamProxyDTO.getUrl(), "拉流地址不能为空");

        try {
            log.info("开始新增流代理 - app: {}, stream: {}",
                streamProxyDTO.getApp(), streamProxyDTO.getStream());

            // 转为DO
            StreamProxyDO streamProxyDO = streamProxyAssembler.dtoToDo(streamProxyDTO);
            streamProxyDO.setCreateTime(LocalDateTime.now());
            streamProxyDO.setUpdateTime(LocalDateTime.now());

            // 插入DB
            boolean success = streamProxyService.save(streamProxyDO);
            if (!success) {
                throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, "数据库插入失败");
            }

            // 清理相关缓存
            clearCache(streamProxyDO.getId(), null, streamProxyDO.getProxyKey());

            log.info("新增流代理成功 - ID: {}, app: , stream: {}",
                streamProxyDO.getId(), streamProxyDTO.getApp(), streamProxyDTO.getStream());

            // 返回ID
            return streamProxyDO.getId();

        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("新增流代理失败 - app: {}, stream: {}, 错误: {}",
                streamProxyDTO.getApp(), streamProxyDTO.getStream(), e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    /** 保留旧查询的等值语义，只有 null 缺省，空串、零值和时间都参与匹配。 */
    private LambdaQueryWrapper<StreamProxyDO> exactQuery(StreamProxyDTO dto) {
        return exactQuery(dto, false);
    }

    private LambdaQueryWrapper<StreamProxyDO> exactQuery(StreamProxyDTO dto, boolean stopped) {
        LambdaQueryWrapper<StreamProxyDO> query = new LambdaQueryWrapper<>();
        if (dto == null) {
            return query;
        }
        String extend = streamProxyAssembler.persistedExtend(dto);
        return query.eq(dto.getId() != null, StreamProxyDO::getId, dto.getId())
            .eq(dto.getCreateTime() != null, StreamProxyDO::getCreateTime, dto.getCreateTime())
            .eq(dto.getUpdateTime() != null, StreamProxyDO::getUpdateTime, dto.getUpdateTime())
            .eq(dto.getApp() != null, StreamProxyDO::getApp, dto.getApp())
            .eq(dto.getStream() != null, StreamProxyDO::getStream, dto.getStream())
            .eq(dto.getUrl() != null, StreamProxyDO::getUrl, dto.getUrl())
            .eq(dto.getStatus() != null, StreamProxyDO::getStatus, dto.getStatus())
            .eq(!stopped && dto.getOnlineStatus() != null, StreamProxyDO::getOnlineStatus, dto.getOnlineStatus())
            .in(stopped, StreamProxyDO::getOnlineStatus, 0, 1)
            .eq(dto.getProxyKey() != null, StreamProxyDO::getProxyKey, dto.getProxyKey())
            .eq(dto.getServerId() != null, StreamProxyDO::getServerId, dto.getServerId())
            .eq(dto.getDescription() != null, StreamProxyDO::getDescription, dto.getDescription())
            .eq(extend != null, StreamProxyDO::getExtend, extend);
    }

    /**
     * 模板方法：条件更新数据（通用版本）
     * 标准的数据更新流程：校验参数 -> 根据查询条件查找记录 -> 应用更新内容 -> 更新数据库
     * 
     * @param queryDTO 查询条件DTO（用于定位要更新的记录）
     * @param updateDTO 更新内容DTO（要设置的字段值）
     * @return 更新记录的ID
     * @throws IllegalArgumentException 当必要参数为空时
     * @throws RuntimeException 当数据库操作失败时或未找到记录时
     */
    public Long update(StreamProxyDTO queryDTO, StreamProxyDTO updateDTO) {
        return update(queryDTO, updateDTO, null);
    }

    private Long update(StreamProxyDTO queryDTO, StreamProxyDTO updateDTO, String operation) {
        // 校验参数
        Assert.notNull(queryDTO, "查询条件不能为空");
        Assert.notNull(updateDTO, "更新内容不能为空");
        LambdaQueryWrapper<StreamProxyDO> queryWrapper = exactQuery(queryDTO);
        Assert.isTrue(!queryWrapper.isEmptyOfWhere(), "请指定更新条件");

        try {
            log.info("开始条件更新流代理 - 查询条件: ID={}, app={}, stream={}",
                queryDTO.getId(), queryDTO.getApp(), queryDTO.getStream());

            // 1. 先根据查询条件找到现有记录
            queryWrapper.last("limit 1");
            StreamProxyDO existingRecord = streamProxyService.getOne(queryWrapper);

            if (existingRecord == null) {
                throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_NOT_FOUND, "未找到要更新的记录");
            }

            writeChange(existingRecord, updateDTO, operation);
            log.info("条件更新流代理成功 - ID: {}", existingRecord.getId());
            return existingRecord.getId();

        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("条件更新流代理失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    private void writeChange(StreamProxyDO current, StreamProxyDTO change, String operation) {
        StreamProxyDO update = streamProxyAssembler.dtoToDo(change);
        update.setId(current.getId());
        update.setUpdateTime(LocalDateTime.now());
        if (!streamProxyService.writeLifecycle(update, operation)) {
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, "数据库更新失败");
        }
        clearCache(current.getId(), current.getProxyKey(), update.getProxyKey());
    }

    /** ZLM 流回调只更新所属节点。旧代理或旧回调未提供节点时仍按原应用和流名匹配。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean updateFromStreamHook(StreamProxyDTO observed, String source, boolean online, String extend) {
        if (differentNode(observed.getServerId(), source)) {
            return false;
        }
        // 构造回调扩展信息期间代理可能已改绑。沿用生命周期写锁，按原始节点标识精确比较。
        Long id = observed.getId();
        if (lifecycle().lockTarget(id) == null) {
            return false;
        }
        StreamProxyDO current = streamProxyService.getById(id);
        if (current == null || !observed.getApp().equals(current.getApp())
            || !observed.getStream().equals(current.getStream()) || differentNode(current.getServerId(), source)) {
            return false;
        }
        var change = new StreamProxyDTO();
        change.setOnlineStatus(online ? 1 : 0);
        change.setExtend(extend);
        writeChange(current, change, null);
        return true;
    }

    private static boolean differentNode(String owner, String source) {
        return StringUtils.hasText(owner) && StringUtils.hasText(source) && !owner.equals(source);
    }

    /**
     * 模板方法：更新数据（便捷版本，兼容旧接口）
     * 当传入对象包含ID时，使用ID查询；否则使用其他字段组合查询
     * 
     * @param streamProxyDTO 包含查询条件和更新内容的DTO
     * @return 更新记录的ID
     * @throws IllegalArgumentException 当必要参数为空时
     * @throws RuntimeException 当数据库操作失败时
     */
    public Long update(StreamProxyDTO streamProxyDTO) {
        Assert.notNull(streamProxyDTO, "代理信息不能为空");

        // 构建查询条件DTO
        StreamProxyDTO queryDTO = new StreamProxyDTO();
        if (streamProxyDTO.getId() != null) {
            queryDTO.setId(streamProxyDTO.getId());
        } else if (streamProxyDTO.getApp() != null && streamProxyDTO.getStream() != null) {
            queryDTO.setApp(streamProxyDTO.getApp());
            queryDTO.setStream(streamProxyDTO.getStream());
        } else if (streamProxyDTO.getProxyKey() != null) {
            queryDTO.setProxyKey(streamProxyDTO.getProxyKey());
        } else {
            // 如果没有明确的查询条件，使用原对象作为查询条件
            queryDTO = streamProxyDTO;
        }

        // 调用通用的条件更新方法
        return update(queryDTO, streamProxyDTO);
    }

    /**
     * 扩展方法：通过ID更新指定字段
     * 
     * @param id 记录ID
     * @param updateDTO 要更新的字段内容
     * @return 更新记录的ID
     */
    public Long updateById(Long id, StreamProxyDTO updateDTO) {
        Assert.notNull(id, "ID不能为空");
        Assert.notNull(updateDTO, "更新内容不能为空");

        StreamProxyDTO queryDTO = new StreamProxyDTO();
        queryDTO.setId(id);

        return update(queryDTO, updateDTO);
    }

    /**
     * 模板方法：单条查询
     * 标准的数据查询流程：校验参数 -> 转换DO条件 -> 查询数据库 -> 转换并返回DTO
     *
     * @param streamProxyDTO 查询条件（支持ID、app+stream、proxyKey等条件）
     * @return 查询结果DTO，未找到时返回null
     * @throws IllegalArgumentException 当查询条件为空时
     */
    public StreamProxyDTO get(StreamProxyDTO streamProxyDTO) {
        // 校验DB not null 参数
        Assert.notNull(streamProxyDTO, "查询条件不能为空");

        try {
            log.debug("开始查询流代理 - ID: {}, app: {}, stream: {}",
                streamProxyDTO.getId(), streamProxyDTO.getApp(),
                streamProxyDTO.getStream());

            LambdaQueryWrapper<StreamProxyDO> queryWrapper = exactQuery(streamProxyDTO);
            queryWrapper.last("limit 1");
            StreamProxyDO existingRecord = streamProxyService.getOne(queryWrapper);
            if (existingRecord == null) {
                log.debug("未找到匹配的流代理记录");
                return null;
            }

            // 转换并返回DTO
            StreamProxyDTO resultDTO = streamProxyAssembler.doToDto(existingRecord);
            log.debug("查询流代理成功 - ID: {}", existingRecord.getId());

            return resultDTO;

        } catch (Exception e) {
            log.error("查询流代理失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    /**
     * 模板方法：删除单条记录
     * 标准的单条删除流程：校验参数 -> 通过唯一索引查找 -> 删除数据库记录 -> 清理缓存
     * 删除策略：优先使用ID，其次使用proxyKey，最后使用app+stream
     *
     * @param streamProxyDTO 删除条件（必须包含唯一索引字段）
     * @return 删除结果，true表示删除成功，false表示未找到记录
     * @throws IllegalArgumentException 当删除条件为空或无效时
     * @throws RuntimeException 当数据库操作失败时
     */
    public Boolean deleteOne(StreamProxyDTO streamProxyDTO) {
        // 校验DB not null 参数
        Assert.notNull(streamProxyDTO, "删除条件不能为空");

        Assert.isTrue(streamProxyDTO.getId() != null || StringUtils.hasText(streamProxyDTO.getProxyKey())
            || (StringUtils.hasText(streamProxyDTO.getApp()) && StringUtils.hasText(streamProxyDTO.getStream())),
            "请指定代理ID、代理key或应用和流名称");

        try {
            log.info("开始删除单条流代理 - ID: {}, app: {}, stream: {}",
                streamProxyDTO.getId(),
                streamProxyDTO.getApp(), streamProxyDTO.getStream());

            StreamProxyDO streamProxyDO = streamProxyAssembler.dtoToDo(streamProxyDTO);
            LambdaQueryWrapper<StreamProxyDO> queryWrapper = new LambdaQueryWrapper<>();

            // 构建删除查询条件，优先使用ID，其次proxyKey，最后app+stream
            if (streamProxyDO.getId() != null) {
                queryWrapper.eq(StreamProxyDO::getId, streamProxyDO.getId());
            } else if (StringUtils.hasText(streamProxyDO.getProxyKey())) {
                queryWrapper.eq(StreamProxyDO::getProxyKey, streamProxyDO.getProxyKey());
            } else {
                queryWrapper.eq(StreamProxyDO::getApp, streamProxyDO.getApp())
                    .eq(StreamProxyDO::getStream, streamProxyDO.getStream());
            }

            queryWrapper.last("limit 1");
            StreamProxyDO existingRecord = streamProxyService.getOne(queryWrapper);
            if (existingRecord == null) {
                log.warn("未找到要删除的流代理记录 - ID: {}, app: {}, stream: {}",
                    streamProxyDTO.getId(),
                    streamProxyDTO.getApp(), streamProxyDTO.getStream());
                return false;
            }
            // 执行删除操作
            boolean success = streamProxyService.removeById(existingRecord);
            if (!success) {
                throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, "数据库删除失败");
            }

            // 清理相关缓存
            clearCache(existingRecord.getId(), existingRecord.getProxyKey(), null);

            log.info("删除单条流代理成功 - ID: {}, app: {}, stream: {}",
                existingRecord.getId(), existingRecord.getApp(),
                existingRecord.getStream());

            return true;

        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("删除单条流代理失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    /**
     * 模板方法：批量删除记录
     * 标准的批量删除流程：校验参数 -> 转换DO条件 -> 查询匹配记录 -> 批量删除 -> 清理缓存
     * 注意：批量删除可能删除多条记录，不校验必须使用唯一索引
     * 上游需要确认是使用 deleteOne 还是此方法
     *
     * @param streamProxyDTO 删除条件（支持多种条件组合）
     * @return 删除结果，true表示删除成功（包括删除0条记录），false表示操作失败
     * @throws IllegalArgumentException 当删除条件为空时
     * @throws RuntimeException 当数据库操作失败时
     */
    public Boolean deleteBatch(StreamProxyDTO streamProxyDTO) {
        validateBatchDelete(streamProxyDTO);

        try {
            log.info("开始批量删除流代理 - app: {}, stream: {}, status: {}, onlineStatus: {}",
                streamProxyDTO.getApp(), streamProxyDTO.getStream(), streamProxyDTO.getStatus(),
                streamProxyDTO.getOnlineStatus());

            LambdaQueryWrapper<StreamProxyDO> queryWrapper = exactQuery(streamProxyDTO);
            Assert.isTrue(!queryWrapper.isEmptyOfWhere(), "请指定批量删除条件");

            // 先查询要删除的记录，用于清理缓存
            List<StreamProxyDO> toDeleteRecords = streamProxyService.list(queryWrapper);
            if (toDeleteRecords.isEmpty()) {
                log.info("未找到匹配的流代理记录，删除条件可能无匹配数据");
                return true;
            }

            log.info("找到{}条匹配记录，准备批量删除", toDeleteRecords.size());

            // 执行批量删除操作
            boolean success = streamProxyService.remove(queryWrapper);
            if (!success) {
                throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, "数据库批量删除失败");
            }

            // 批量清理相关缓存
            for (StreamProxyDO record : toDeleteRecords) {
                clearCache(record.getId(), record.getProxyKey(), null);
            }

            log.info("批量删除流代理成功 - 删除了{}条记录", toDeleteRecords.size());

            return true;

        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("批量删除流代理失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    private void validateBatchDelete(StreamProxyDTO streamProxyDTO) {
        // 校验DB not null 参数
        Assert.notNull(streamProxyDTO, "删除条件不能为空");

        Assert.isTrue(streamProxyDTO.getId() != null || StringUtils.hasText(streamProxyDTO.getProxyKey())
            || StringUtils.hasText(streamProxyDTO.getApp()) || StringUtils.hasText(streamProxyDTO.getStream())
            || StringUtils.hasText(streamProxyDTO.getServerId()) || StringUtils.hasText(streamProxyDTO.getUrl())
            || streamProxyDTO.getStatus() != null || streamProxyDTO.getOnlineStatus() != null
            || StringUtils.hasText(streamProxyDTO.getDescription()) || StringUtils.hasText(streamProxyDTO.getExtend())
            || streamProxyDTO.getExtendObj() != null, "请指定批量删除条件");
    }

    /** 内部快照只在 Manager 与领域服务间传递，不加入接口 DTO、缓存或 extend。 */
    public record Target(StreamProxyDTO row, String generation, String operation) {}
    public record Operation(Target target, String id) {}

    private StreamProxyMapper lifecycle() {
        return (StreamProxyMapper) streamProxyService.getBaseMapper();
    }

    private List<Target> snapshots(LambdaQueryWrapper<StreamProxyDO> query) {
        try {
            return lifecycle().snapshots(query).stream()
                .map(r -> new Target(streamProxyAssembler.doToDto(r), r.getGeneration(), r.getOperationId())).toList();
        } catch (RuntimeException e) {
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    public Target target(StreamProxyDTO selector) {
        var query = exactQuery(selector);
        Assert.isTrue(!query.isEmptyOfWhere(), "请指定代理条件");
        return snapshots(query.last("limit 1")).stream().findFirst().orElse(null);
    }

    public Target targetById(Long id) {
        Assert.notNull(id, "代理ID不能为空");
        var key = new StreamProxyDTO();
        key.setId(id);
        return target(key);
    }

    /** enabled 是独立的定时选择条件，与业务状态 status 不同，不加入接口 DTO。 */
    public record Probe(StreamProxyDTO row, String generation, Integer enabled) {}

    private Probe probe(StreamProxyMapper.Snapshot snapshot) {
        return snapshot == null || !StringUtils.hasText(snapshot.getGeneration()) ? null
            : new Probe(streamProxyAssembler.doToDto(snapshot), snapshot.getGeneration(), snapshot.getEnabled());
    }

    public Probe prepareProbe(Long id) {
        Assert.notNull(id, "代理ID不能为空");
        // 与生命周期操作一致，不在调用方事务内发出远程请求。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return null;
        }
        try {
            return probe(lifecycle().idleProbe(id, false));
        } catch (RuntimeException e) {
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    /** 远程请求结束后才进入短事务。同值也复查快照，但不加写锁、不更新或清缓存。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean completeProbe(Probe expected, boolean online) {
        Long id = expected.row().getId();
        Integer status = online ? 1 : 0;
        boolean changed = !status.equals(expected.row().getOnlineStatus());
        try {
            if (changed && lifecycle().lockTarget(id) == null) {
                return false;
            }
            var current = lifecycle().idleProbe(id, changed);
            // 重建可保留全部字段；反之，下线、enabled 和扩展变化未必改变代次。
            if (!expected.equals(probe(current))) {
                return false;
            }
            if (changed) {
                var change = new StreamProxyDTO();
                change.setOnlineStatus(status);
                writeChange(current, change, null);
            }
            return true;
        } catch (ServiceException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    public List<Target> deletionTargets(StreamProxyDTO filter) {
        validateBatchDelete(filter);
        var query = exactQuery(filter);
        Assert.isTrue(!query.isEmptyOfWhere(), "请指定批量删除条件");
        return snapshots(query);
    }

    /** 操作意图先独立落库。进程退出后禁止自动按时间接管尚未确认的远程命令。 */
    public Operation begin(Target target, boolean deleting) {
        String prior = target.operation();
        if (!StringUtils.hasText(target.generation()) || TransactionSynchronizationManager.isActualTransactionActive()
            || (prior != null && !(deleting && prior.startsWith("retry:")))) {
            return null;
        }
        String id = (deleting ? "delete:" : "change:") + UUID.randomUUID();
        return lifecycle().beginOperation(target.row().getId(), target.generation(), prior, id) == 1
            ? new Operation(target, id) : null;
    }

    /** 同键重启会改变代次，只有本次意图可结清。结果不明时允许显式重试删除，禁止交叉启动。 */
    public void finish(Operation intent, boolean retryDelete) {
        String next = retryDelete ? "retry:" + UUID.randomUUID() : null;
        lifecycle().finishOperation(intent.target().row().getId(), intent.id(), next);
    }

    /** 远端已停流，即使未收到下线回调或后续业务写入回滚，也不能接受停流前的探测。 */
    public void finishStopped(Operation intent) {
        var target = intent.target();
        lifecycle().finishStopped(target.row().getId(), intent.id(), target.generation(), UUID.randomUUID().toString());
    }

    public boolean updateOwned(Operation intent, StreamProxyDTO change) {
        var key = new StreamProxyDTO();
        key.setId(intent.target().row().getId());
        return update(key, change, intent.id()) != null;
    }

    public StreamProxyDTO current(Operation intent) {
        var current = targetById(intent.target().row().getId());
        return current != null && intent.id().equals(current.operation()) ? current.row() : null;
    }

    private LambdaQueryWrapper<StreamProxyDO> deletionQuery(Operation intent, StreamProxyDTO filter,
        boolean confirmed) {
        StreamProxyDTO row = intent.target().row();
        Assert.notNull(row.getId(), "代理ID不能为空");
        // 仅已按原条件选中、且同代确认停流后，允许在线 1 变成 0。其他条件逐项保留。
        boolean stopped = confirmed && filter != null && Integer.valueOf(1).equals(filter.getOnlineStatus())
            && Integer.valueOf(1).equals(row.getOnlineStatus()) && StringUtils.hasText(row.getProxyKey());
        var query = exactQuery(filter, stopped).eq(StreamProxyDO::getId, row.getId())
            .eq(StreamProxyDO::getApp, row.getApp()).eq(StreamProxyDO::getStream, row.getStream())
            .eq(StreamProxyDO::getUrl, row.getUrl())
            .eq(row.getProxyKey() != null, StreamProxyDO::getProxyKey, row.getProxyKey())
            .isNull(row.getProxyKey() == null, StreamProxyDO::getProxyKey)
            .eq(row.getServerId() != null, StreamProxyDO::getServerId, row.getServerId())
            .isNull(row.getServerId() == null, StreamProxyDO::getServerId);
        if (!StringUtils.hasText(row.getProxyKey())) {
            query.eq(StreamProxyDO::getOnlineStatus, 0);
        }
        return query;
    }

    public boolean stillMatchesDeletion(Operation intent, StreamProxyDTO filter, boolean stopped) {
        var target = intent.target();
        var query = lifecycle().owned(deletionQuery(intent, filter, stopped), target.row().getId(),
            intent.id(), target.generation());
        return streamProxyService.count(query) == 1;
    }

    /** 远端确认可能晚到。用原代次与操作号做条件写，再在短事务内删除，避免旧快照跨过并发上线。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean removeConfirmed(Operation intent, StreamProxyDTO filter) {
        var target = intent.target();
        var row = target.row();
        String committing = "confirm:" + UUID.randomUUID();
        if (lifecycle().lockTarget(row.getId()) == null
            || lifecycle().beginOperation(row.getId(), target.generation(), intent.id(), committing) != 1) {
            return false;
        }
        var confirmed = new Operation(target, committing);
        if (!streamProxyService.remove(deletionQuery(confirmed, filter, true))) {
            if (StringUtils.hasText(row.getProxyKey())) {
                finishStopped(confirmed);
            } else {
                finish(confirmed, false);
            }
            return false;
        }
        clearCache(row.getId(), row.getProxyKey(), null);
        return true;
    }

    /**
     * 模板方法：分页查询
     * 标准的分页查询流程：校验参数 -> 转换DO条件 -> 分页查询数据库 -> 转换记录为DTO -> 返回Page<DTO>
     *
     * @param streamProxyDTO 查询条件（可为null表示查询所有）
     * @param page 页码（从1开始）
     * @param size 页大小
     * @return 分页结果Page<StreamProxyDTO>
     * @throws IllegalArgumentException 当分页参数无效时
     * @throws RuntimeException 当数据库操作失败时
     */
    public Page<StreamProxyDTO> getPage(StreamProxyDTO streamProxyDTO, int page, int size) {
        validatePage(page, size);

        try {
            log.debug("开始分页查询流代理 - page: {}, size: {}", page, size);

            LambdaQueryWrapper<StreamProxyDO> queryWrapper = exactQuery(streamProxyDTO);
            // 默认按创建时间降序排列
            queryWrapper.orderByDesc(StreamProxyDO::getCreateTime);

            Page<StreamProxyDTO> dtoPage = loadPage(queryWrapper, page, size);
            log.debug("分页查询流代理成功 - 总记录数: {}, 当前页: {}, 页大小: {}, 总页数: {}",
                dtoPage.getTotal(), dtoPage.getCurrent(), dtoPage.getSize(), dtoPage.getPages());

            return dtoPage;

        } catch (Exception e) {
            log.error("分页查询流代理失败 - page: {}, size: {}, 错误: {}", page, size, e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    /** 同步使用独立的 enabled 列（实体未映射），空字符串节点仍由同步逻辑处理。 */
    public Page<StreamProxyDTO> getEnabledSyncPage(int page, int size) {
        validatePage(page, size);
        LambdaQueryWrapper<StreamProxyDO> query = new QueryWrapper<StreamProxyDO>()
            .eq("enabled", 1).lambda()
            .isNotNull(StreamProxyDO::getServerId)
            .orderByAsc(StreamProxyDO::getId);
        return loadPage(query, page, size);
    }

    private void validatePage(int page, int size) {
        // 校验DB not null 参数
        if (page < 1) {
            throw new IllegalArgumentException("页码必须大于0");
        }
        if (size < 1 || size > 1000) {
            throw new IllegalArgumentException("页大小必须在1-1000之间");
        }
    }

    private Page<StreamProxyDTO> loadPage(LambdaQueryWrapper<StreamProxyDO> query, int page, int size) {
        Page<StreamProxyDO> result = streamProxyService.page(new Page<>(page, size), query);
        Page<StreamProxyDTO> dtoPage = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        dtoPage.setRecords(streamProxyAssembler.doListToDtoList(result.getRecords()));
        return dtoPage;
    }

    /**
     * 模版方法必要的扩展，通过Id，或者一位索引查询
     * 
     * @param id
     * @return
     */
    public StreamProxyDTO getById(Long id) {
        Assert.notNull(id, "ID不能为空");
        StreamProxyDTO streamProxyDTO = new StreamProxyDTO();
        streamProxyDTO.setId(id);
        return get(streamProxyDTO);
    }

    /**
     * 创建拉流代理
     * 使用标准模板方法实现
     *
     * @param streamProxyDTO 代理信息
     * @return 代理ID
     */
    public Long createStreamProxy(StreamProxyDTO streamProxyDTO) {
        if (streamProxyDTO.getStatus() == null) {
            streamProxyDTO.setStatus(1); // 默认启用
        }
        if (streamProxyDTO.getOnlineStatus() == null) {
            streamProxyDTO.setOnlineStatus(0); // 默认离线
        }

        return add(streamProxyDTO);
    }

    /**
     * 模板扩展方法：带操作日志的更新拉流代理
     * 使用通用操作日志记录模板，简化重复代码
     *
     * @param streamProxyDTO 代理信息
     * @param operationDesc 操作描述
     * @return 是否更新成功
     */
    public Boolean updateStreamProxy(StreamProxyDTO streamProxyDTO, String operationDesc) {
        return executeWithOperationLogging(streamProxyDTO, operationDesc, () -> {
            Long result = update(streamProxyDTO);
            return result != null;
        });
    }

    /**
     * 分页查询拉流代理
     * 使用标准模板方法实现
     *
     * @param page 页码
     * @param size 页大小
     * @return 分页结果
     */
    public Page<StreamProxyDTO> getProxyPage(int page, int size) {
        return getPage(null, page, size);
    }

    /**
     * 模板扩展方法：带操作日志的删除拉流代理
     * 使用通用操作日志记录模板，简化重复代码
     *
     * @param streamProxyDTO 删除条件（支持ID、app+stream、proxyKey等多种条件）
     * @param operationDesc 操作描述
     * @return 是否成功删除
     */
    public boolean deleteStreamProxy(StreamProxyDTO streamProxyDTO, String operationDesc) {
        return executeWithOperationLogging(streamProxyDTO, operationDesc, () -> deleteOne(streamProxyDTO));
    }

    /**
     * 根据ID删除拉流代理（兼容旧接口）
     * 使用标准带日志的删除方法实现
     *
     * @param id 代理ID
     * @param operationDesc 操作描述
     * @return 是否成功
     */
    public boolean deleteStreamProxyById(Long id, String operationDesc) {
        Assert.notNull(id, "代理ID不能为空");

        StreamProxyDTO deleteDTO = new StreamProxyDTO();
        deleteDTO.setId(id);
        return deleteStreamProxy(deleteDTO, operationDesc);
    }

    /**
     * 模板扩展方法：根据代理key删除拉流代理
     * 使用通用操作日志记录模板，简化重复代码
     *
     * @param proxyKey 代理key（DB唯一键）
     * @param operationDesc 操作描述
     * @return 是否成功删除
     */
    public boolean deleteByProxyKey(String proxyKey, String operationDesc) {
        Assert.hasText(proxyKey, "代理key不能为空");

        // 构建删除条件（仅支持DB唯一键proxyKey）
        StreamProxyDTO deleteDTO = new StreamProxyDTO();
        deleteDTO.setProxyKey(proxyKey);

        return executeWithOperationLogging(deleteDTO, operationDesc, () -> deleteOne(deleteDTO));
    }

    /**
     * 模板扩展方法：批量删除拉流代理
     * 使用通用批量操作日志记录模板，简化重复代码
     *
     * @param streamProxyDTO 删除条件（支持多种条件组合）
     * @param operationDesc 操作描述
     * @return 是否成功删除
     */
    public boolean deleteBatchStreamProxy(StreamProxyDTO streamProxyDTO, String operationDesc) {
        return executeWithOperationLogging(streamProxyDTO, operationDesc, () -> deleteBatch(streamProxyDTO));
    }

    /**
     * 模板扩展方法：添加拉流代理
     * 使用通用批量操作日志记录模板，简化重复代码
     *
     * @param streamProxyDTO 删除条件（支持多种条件组合）
     * @param operationDesc 操作描述
     * @return 是否成功删除
     */
    public Long addStreamProxy(StreamProxyDTO streamProxyDTO, String operationDesc) {
        return executeWithOperationLogging(streamProxyDTO, operationDesc, () -> add(streamProxyDTO));
    }

    /**
     * 更新流代理在线状态
     * 使用标准模板方法实现，底层已包含存在性检查
     * 
     * @param id 流代理ID
     * @param onlineStatus 在线状态 1在线 0离线
     * @param operationDesc 操作描述
     * @return 更新结果
     */
    public boolean updateStreamProxyOnlineStatus(Long id, Integer onlineStatus, String operationDesc) {
        Assert.notNull(id, "代理ID不能为空");
        Assert.notNull(onlineStatus, "在线状态不能为空");

        try {
            log.info("开始{} - 代理ID: {}, 在线状态: {}", operationDesc, id, onlineStatus);

            // 构建更新条件：仅包含ID和要更新的字段
            StreamProxyDTO updateDTO = new StreamProxyDTO();
            updateDTO.setId(id);
            updateDTO.setOnlineStatus(onlineStatus);

            // 使用带操作日志的更新模板方法，底层已包含存在性检查
            return updateStreamProxy(updateDTO, operationDesc);
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("失败 - 代理ID: {}, 在线状态: {}, 错误: {}", operationDesc, id, onlineStatus, e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

    /**
     * 更新流代理密钥
     * 使用标准模板方法实现，底层已包含存在性检查
     * 
     * @param id 流代理ID
     * @param proxyKey 代理密钥
     * @param operationDesc 操作描述
     * @return 更新结果
     */
    public boolean updateStreamProxyKey(Long id, String proxyKey, String operationDesc) {
        Assert.notNull(id, "代理ID不能为空");
        Assert.hasText(proxyKey, "代理密钥不能为空");

        try {
            log.info("开始{} - 代理ID: {}", operationDesc, id);

            // 构建更新条件：仅包含ID和要更新的字段
            StreamProxyDTO updateDTO = new StreamProxyDTO();
            updateDTO.setId(id);
            updateDTO.setProxyKey(proxyKey);

            // 使用带操作日志的更新模板方法，底层已包含存在性检查
            return updateStreamProxy(updateDTO, operationDesc);
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("{}失败 - 代理ID: {}, 异常类型: {}", operationDesc, id, e.getClass().getSimpleName());
            throw new ServiceException(ServiceExceptionEnum.STREAM_PROXY_OPERATION_FAILED, e.getMessage());
        }
    }

}