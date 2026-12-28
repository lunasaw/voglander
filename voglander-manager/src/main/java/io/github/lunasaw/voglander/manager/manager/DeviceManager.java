package io.github.lunasaw.voglander.manager.manager;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.luna.common.check.Assert;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.assembler.DeviceAssembler;
import io.github.lunasaw.voglander.manager.cache.DelayedCacheEviction;
import io.github.lunasaw.voglander.manager.cache.DeviceCacheKey;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceQueryDTO;
import io.github.lunasaw.voglander.manager.domaon.qo.DeviceExactQuery;
import io.github.lunasaw.voglander.manager.event.EventAssetIdentity;
import io.github.lunasaw.voglander.manager.event.EventRegistrationIdentityManager;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.config.DatabaseTypeDetector;
import io.github.lunasaw.voglander.repository.device.DevicePageProjection;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import lombok.extern.slf4j.Slf4j;

/**
 * 设备管理器
 * 遵循标准Manager层模板方法设计模式
 *
 * <p>
 * 核心模板方法：
 * </p>
 * <ul>
 * <li>{@link #add(DeviceDTO)} - 标准新增模板</li>
 * <li>{@link #update(DeviceDTO, DeviceDTO)} - 条件更新模板</li>
 * <li>{@link #updateById(Long, DeviceDTO)} - ID更新扩展方法</li>
 * <li>{@link #get(DeviceDTO)} - 单条查询模板</li>
 * <li>{@link #deleteOne(DeviceDTO)} - 单条删除模板</li>
 * <li>{@link #deleteBatch(DeviceDTO)} - 批量删除模板</li>
 * <li>{@link #getPage(DeviceDTO, int, int)} - 分页查询模板</li>
 * </ul>
 *
 * <p>
 * 兼容方法（保持Controller层接口兼容）：
 * </p>
 * <ul>
 * <li>{@link #createDevice(DeviceDTO)} - 兼容原创建接口</li>
 * <li>{@link #updateDevice(DeviceDTO)} - 兼容原更新接口</li>
 * <li>{@link #saveOrUpdate(DeviceDTO)} - 兼容原保存更新接口</li>
 * <li>其他查询方法保持不变</li>
 * </ul>
 *
 * @author luna
 * @date 2023/12/30
 */
@Slf4j
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class DeviceManager {

    @Autowired
    private DeviceService deviceService;

    @Autowired
    private ObjectProvider<DeviceRegistrationManager> registrations;

    @Autowired
    private DeviceAssembler deviceAssembler;

    @Autowired
    private CacheManager        cacheManager;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    @Autowired(required = false)
    private io.github.lunasaw.voglander.manager.routing.DeviceNodeRouteService deviceNodeRouteService;

    @Autowired(required = false)
    private EventRegistrationIdentityManager eventRegistrations;

    private DelayedCacheEviction delayedEviction;

    private boolean sqlite;

    @Autowired
    void configureDatabase(DataSource dataSource) {
        sqlite = DatabaseTypeDetector.detectDbType(dataSource) == DbType.SQLITE;
    }

    // 分别记录成功写库的本地时刻和已接受的最新心跳，合并不延长窗口。
    private record HeartbeatWindow(long persistedAtMs, Integer status, LocalDateTime latest) {
    }

    private final ConcurrentHashMap<String, HeartbeatWindow> heartbeatWindows = new ConcurrentHashMap<>();

    /**
     * 心跳合并窗口（毫秒）
     * 在此窗口内的心跳只更新缓存，不写数据库
     * 默认 30000ms (30秒)
     */
    private long coalesceWindowMs = 30000L;

    // ================================
    // 核心模板方法
    // ================================

    /**
     * 模板方法：新增数据
     * 标准流程：校验参数 -> 转换DO -> 插入数据库 -> 返回ID
     * 注意：默认值依赖数据库字段默认值，不在代码中设置
     */
    @Transactional(rollbackFor = Exception.class)
    public Long add(DeviceDTO deviceDTO) {
        return add(deviceDTO, false);
    }

    private Long add(DeviceDTO deviceDTO, boolean deferEviction) {
        // 校验必要参数
        Assert.notNull(deviceDTO, "设备信息不能为空");
        Assert.hasText(deviceDTO.getDeviceId(), "设备ID不能为空");
        Assert.hasText(deviceDTO.getIp(), "设备IP不能为空");
        Assert.notNull(deviceDTO.getPort(), "设备端口不能为空");
        Assert.notNull(deviceDTO.getType(), "设备类型不能为空");

        // 检查设备ID是否已存在
        DeviceDTO queryDTO = new DeviceDTO();
        queryDTO.setDeviceId(deviceDTO.getDeviceId());
        DeviceDTO existingDevice = get(queryDTO);
        if (existingDevice != null) {
            throw new ServiceException(ServiceExceptionEnum.BUSINESS_EXCEPTION, "设备ID已存在: " + deviceDTO.getDeviceId());
        }

        try {
            // 转为DO
            DeviceDO deviceDO = deviceAssembler.toDeviceDO(deviceDTO);
            deviceDO.setCreateTime(LocalDateTime.now());
            deviceDO.setUpdateTime(LocalDateTime.now());

            // 插入DB（依赖数据库默认值）
            boolean success = deviceService.save(deviceDO);
            if (!success) {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, "数据库插入失败");
            }
            syncEventDeviceRegistration(null, deviceDO);

            // 清理相关缓存
            evictAfterWrite(deferEviction, () -> clearCache(deviceDO.getId(), null, deviceDO.getDeviceId()));

            return deviceDO.getId();
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("新增设备失败 - 错误: {}", e.getMessage(), e);
            var failure = new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
            if (deferEviction) {
                failure.initCause(e);
            }
            throw failure;
        }
    }

    /**
     * 模板方法：条件更新数据（通用版本）
     * 标准流程：校验参数 -> 根据查询条件查找记录 -> 应用更新内容 -> 更新数据库
     * 查询条件和更新内容完全分离，提供最大的灵活性
     */
    @Transactional(rollbackFor = Exception.class)
    public Long update(DeviceDTO queryDTO, DeviceDTO updateDTO) {
        Assert.notNull(queryDTO, "查询条件不能为空");
        Assert.notNull(updateDTO, "更新内容不能为空");

        try {
            LambdaQueryWrapper<DeviceDO> queryWrapper = new LambdaQueryWrapper<>();

            // 使用condition参数避免空值判断，只有非空时才添加条件
            queryWrapper.eq(queryDTO.getId() != null, DeviceDO::getId, queryDTO.getId())
                .eq(queryDTO.getDeviceId() != null, DeviceDO::getDeviceId, queryDTO.getDeviceId())
                .eq(queryDTO.getStatus() != null, DeviceDO::getStatus, queryDTO.getStatus())
                .eq(queryDTO.getName() != null, DeviceDO::getName, queryDTO.getName())
                .eq(queryDTO.getIp() != null, DeviceDO::getIp, queryDTO.getIp())
                .eq(queryDTO.getPort() != null, DeviceDO::getPort, queryDTO.getPort())
                .eq(queryDTO.getServerIp() != null, DeviceDO::getServerIp, queryDTO.getServerIp())
                .eq(queryDTO.getType() != null, DeviceDO::getType, queryDTO.getType())
                .last("limit 1");

            DeviceDO existingRecord = deviceService.getOne(queryWrapper);
            if (existingRecord == null) {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_NOT_FOUND, "未找到要更新的记录");
            }

            // 应用更新内容
            DeviceDO updateDO = toUpdateRow(updateDTO);
            updateDO.setId(existingRecord.getId());
            updateDO.setUpdateTime(LocalDateTime.now());

            // 保留不更新的字段
            if (updateDTO.getCreateTime() == null) {
                updateDO.setCreateTime(existingRecord.getCreateTime());
            }

            boolean success = deviceService.updateById(updateDO);
            if (!success) {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, "数据库更新失败");
            }
            syncEventDeviceRegistration(existingRecord, updateDO);

            clearAfterUpdate(existingRecord, updateDO);
            return updateDO.getId();
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("条件更新设备失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
        }
    }

    /**
     * 扩展方法：通过ID更新指定字段
     * 最常用的更新方式，直接通过主键ID更新指定字段
     */
    @Transactional(rollbackFor = Exception.class)
    public Long updateById(Long id, DeviceDTO updateDTO) {
        return updateById(id, updateDTO, false);
    }

    private Long updateById(Long id, DeviceDTO updateDTO, boolean deferEviction) {
        Assert.notNull(id, "设备ID不能为空");
        Assert.notNull(updateDTO, "更新内容不能为空");

        try {
            DeviceDO existingRecord = deviceService.getById(id);
            if (existingRecord == null) {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_NOT_FOUND, "设备不存在，ID: " + id);
            }

            DeviceDO updateDO = toUpdateRow(updateDTO);
            updateDO.setId(id);
            updateDO.setUpdateTime(LocalDateTime.now());

            // 保留不更新的字段
            if (updateDTO.getCreateTime() == null) {
                updateDO.setCreateTime(existingRecord.getCreateTime());
            }

            boolean success = deviceService.updateById(updateDO);
            if (!success) {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, "数据库更新失败");
            }
            syncEventDeviceRegistration(existingRecord, updateDO);

            evictAfterWrite(deferEviction, () -> clearAfterUpdate(existingRecord, updateDO));
            return id;
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("通过ID更新设备失败 - 错误: {}", e.getMessage(), e);
            var failure = new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
            if (deferEviction) {
                failure.initCause(e);
            }
            throw failure;
        }
    }

    /**
     * 模板方法：单条查询
     * 标准流程：校验参数 -> 转换DO条件 -> 查询数据库 -> 转换并返回DTO
     * 查询实现：使用LambdaQueryWrapper进行类型安全的条件构建
     */
    public DeviceDTO get(DeviceDTO deviceDTO) {
        Assert.notNull(deviceDTO, "查询条件不能为空");

        try {
            LambdaQueryWrapper<DeviceDO> queryWrapper = new LambdaQueryWrapper<>();

            // 使用condition参数避免空值判断，只有非空时才添加条件
            queryWrapper.eq(deviceDTO.getId() != null, DeviceDO::getId, deviceDTO.getId())
                .eq(deviceDTO.getDeviceId() != null, DeviceDO::getDeviceId, deviceDTO.getDeviceId())
                .eq(deviceDTO.getStatus() != null, DeviceDO::getStatus, deviceDTO.getStatus())
                .eq(deviceDTO.getName() != null, DeviceDO::getName, deviceDTO.getName())
                .eq(deviceDTO.getIp() != null, DeviceDO::getIp, deviceDTO.getIp())
                .eq(deviceDTO.getPort() != null, DeviceDO::getPort, deviceDTO.getPort())
                .eq(deviceDTO.getServerIp() != null, DeviceDO::getServerIp, deviceDTO.getServerIp())
                .eq(deviceDTO.getType() != null, DeviceDO::getType, deviceDTO.getType())
                .last("limit 1");

            DeviceDO existingRecord = deviceService.getOne(queryWrapper);
            if (existingRecord == null) {
                return null;
            }

            return deviceAssembler.toDeviceDTO(existingRecord);
        } catch (Exception e) {
            log.error("查询设备失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
        }
    }

    /**
     * 模板方法：删除单条记录
     * 标准流程：校验参数 -> 通过条件查找 -> 删除数据库记录 -> 清理缓存
     * 删除实现：使用LambdaQueryWrapper构建查询条件
     */
    @Transactional(rollbackFor = Exception.class)
    public Boolean deleteOne(DeviceDTO deviceDTO) {
        return deleteOne(deviceDTO, false);
    }

    private Boolean deleteOne(DeviceDTO deviceDTO, boolean deferEviction) {
        Assert.notNull(deviceDTO, "删除条件不能为空");

        try {
            LambdaQueryWrapper<DeviceDO> queryWrapper = new LambdaQueryWrapper<>();

            // 使用condition参数避免空值判断，只有非空时才添加条件
            queryWrapper.eq(deviceDTO.getId() != null, DeviceDO::getId, deviceDTO.getId())
                .eq(deviceDTO.getDeviceId() != null, DeviceDO::getDeviceId, deviceDTO.getDeviceId())
                .eq(deviceDTO.getStatus() != null, DeviceDO::getStatus, deviceDTO.getStatus())
                .eq(deviceDTO.getName() != null, DeviceDO::getName, deviceDTO.getName())
                .eq(deviceDTO.getIp() != null, DeviceDO::getIp, deviceDTO.getIp())
                .eq(deviceDTO.getPort() != null, DeviceDO::getPort, deviceDTO.getPort())
                .eq(deviceDTO.getServerIp() != null, DeviceDO::getServerIp, deviceDTO.getServerIp())
                .eq(deviceDTO.getType() != null, DeviceDO::getType, deviceDTO.getType())
                .last("limit 1");

            DeviceDO existingRecord = deviceService.getOne(queryWrapper);
            if (existingRecord == null) {
                log.warn("要删除的设备不存在");
                return false;
            }

            boolean success = deviceService.removeById(existingRecord.getId());
            if (success) {
                markEventDeviceDeleted(existingRecord);
                evictAfterWrite(deferEviction, () -> clearCache(existingRecord.getId(), existingRecord.getDeviceId(), null));
                return true;
            } else {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, "数据库删除失败");
            }
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("删除设备失败 - 错误: {}", e.getMessage(), e);
            var failure = new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
            if (deferEviction) {
                failure.initCause(e);
            }
            throw failure;
        }
    }

    /** 按主键批量删除，删除前保留业务键，成功后逐台执行缓存双删。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean deleteBatchByIds(List<Long> ids) {
        return deleteBatchByIds(ids, false);
    }

    private boolean deleteBatchByIds(List<Long> ids, boolean deferEviction) {
        if (ids.isEmpty()) {
            return false;
        }
        List<DeviceDO> targets = deviceService.lambdaQuery()
            .select(DeviceDO::getId, DeviceDO::getDeviceId, DeviceDO::getType)
            .in(DeviceDO::getId, ids)
            .list();
        boolean success = deviceService.removeBatchByIds(ids);
        if (success) {
            targets.forEach(this::markEventDeviceDeleted);
            evictAfterWrite(deferEviction, () -> targets.forEach(device ->
                clearCache(device.getId(), device.getDeviceId(), null)));
        }
        return success;
    }

    /**
     * 模板方法：批量删除记录
     * 标准流程：校验参数 -> 转换DO条件 -> 查询匹配记录 -> 批量删除 -> 清理缓存
     * 批量实现：使用LambdaQueryWrapper构建批量删除条件
     */
    @Transactional(rollbackFor = Exception.class)
    public Boolean deleteBatch(DeviceDTO deviceDTO) {
        Assert.notNull(deviceDTO, "删除条件不能为空");

        try {
            LambdaQueryWrapper<DeviceDO> queryWrapper = new LambdaQueryWrapper<>();

            // 使用condition参数避免空值判断，只有非空时才添加条件
            queryWrapper.eq(deviceDTO.getId() != null, DeviceDO::getId, deviceDTO.getId())
                .eq(deviceDTO.getDeviceId() != null, DeviceDO::getDeviceId, deviceDTO.getDeviceId())
                .eq(deviceDTO.getStatus() != null, DeviceDO::getStatus, deviceDTO.getStatus())
                .eq(deviceDTO.getName() != null, DeviceDO::getName, deviceDTO.getName())
                .eq(deviceDTO.getIp() != null, DeviceDO::getIp, deviceDTO.getIp())
                .eq(deviceDTO.getPort() != null, DeviceDO::getPort, deviceDTO.getPort())
                .eq(deviceDTO.getServerIp() != null, DeviceDO::getServerIp, deviceDTO.getServerIp())
                .eq(deviceDTO.getType() != null, DeviceDO::getType, deviceDTO.getType());

            // 先查询要删除的记录，用于清理缓存
            List<DeviceDO> toDelete = deviceService.list(queryWrapper);
            if (toDelete.isEmpty()) {
                log.warn("没有找到要删除的记录");
                return false;
            }

            boolean success = deviceService.remove(queryWrapper);
            if (success) {
                toDelete.forEach(this::markEventDeviceDeleted);
                // 清理每个删除记录的缓存
                for (DeviceDO deleted : toDelete) {
                    clearCache(deleted.getId(), deleted.getDeviceId(), null);
                }
                return true;
            } else {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, "批量删除失败");
            }
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("批量删除设备失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
        }
    }

    /**
     * 模板方法：分页查询
     * 标准流程：校验参数 -> 转换DO条件 -> 分页查询数据库 -> 转换记录为DTO -> 返回Page<DTO>
     * 分页实现：使用LambdaQueryWrapper + 默认排序（创建时间降序）
     */
    public Page<DeviceDTO> getPage(DeviceDTO deviceDTO, int page, int size) {
        return queryDevicePage(deviceQuery(deviceDTO), page, size);
    }

    Page<DeviceDTO> queryDevicePage(LambdaQueryWrapper<DeviceDO> query, int page, int size) {
        if (page < 1)
            throw new IllegalArgumentException("页码必须大于0");
        if (size < 1 || size > 1000)
            throw new IllegalArgumentException("页大小必须在1-1000之间");

        try {
            Page<DeviceDO> pageQuery = new Page<>(page, size);
            Page<DeviceDO> doPage = deviceService.page(pageQuery, query);

            // 转换为DTO分页结果
            Page<DeviceDTO> dtoPage = new Page<>(page, size);
            dtoPage.setTotal(doPage.getTotal());
            dtoPage.setPages(doPage.getPages());
            dtoPage.setCurrent(doPage.getCurrent());
            dtoPage.setSize(doPage.getSize());

            List<DeviceDTO> dtoRecords = deviceAssembler.toDeviceDTOList(doPage.getRecords());
            dtoPage.setRecords(dtoRecords);

            return dtoPage;
        } catch (Exception e) {
            log.error("分页查询设备失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
        }
    }

    private LambdaQueryWrapper<DeviceDO> deviceQuery(DeviceDTO deviceDTO) {
        LambdaQueryWrapper<DeviceDO> queryWrapper = new LambdaQueryWrapper<>();

        // 使用condition参数避免空值判断，只有非空时才添加条件
        if (deviceDTO != null) {
            queryWrapper.eq(deviceDTO.getId() != null, DeviceDO::getId, deviceDTO.getId())
                .eq(deviceDTO.getDeviceId() != null, DeviceDO::getDeviceId, deviceDTO.getDeviceId())
                .eq(deviceDTO.getStatus() != null, DeviceDO::getStatus, deviceDTO.getStatus())
                .like(deviceDTO.getName() != null, DeviceDO::getName, deviceDTO.getName())
                .eq(deviceDTO.getIp() != null, DeviceDO::getIp, deviceDTO.getIp())
                .eq(deviceDTO.getPort() != null, DeviceDO::getPort, deviceDTO.getPort())
                .eq(deviceDTO.getServerIp() != null, DeviceDO::getServerIp, deviceDTO.getServerIp())
                .eq(deviceDTO.getType() != null, DeviceDO::getType, deviceDTO.getType());
        }

        queryWrapper.orderByDesc(DeviceDO::getCreateTime);
        return queryWrapper;
    }

    /**
     * 模板方法：多条件分页查询（S1 设备列表筛选）。
     *
     * <p>
     * 在 {@link #getPage(DeviceDTO, int, int)} 基础上支持时间范围（心跳/注册）与 name/ip 模糊匹配，
     * 由 Web 层 DevicePageReq 经 DeviceWebAssembler 转 {@link DeviceQueryDTO}（毫秒→LocalDateTime）后调用。
     * </p>
     *
     * <p>
     * 强制规范：带 condition 参数的链式 LambdaQueryWrapper，禁止 {@code new LambdaQueryWrapper<>(entity)}；
     * 默认按创建时间降序。subType/protocol 是 VO 派生展示字段、DeviceDO 无对应列，故不作筛选条件。
     * </p>
     *
     * @param query 查询条件（全部可选）
     * @param page  页码（>=1）
     * @param size  页大小（1-1000）
     * @return DTO 分页结果
     */
    public Page<DeviceDTO> getPage(DeviceQueryDTO query, int page, int size) {
        if (page < 1)
            throw new IllegalArgumentException("页码必须大于0");
        if (size < 1 || size > 1000)
            throw new IllegalArgumentException("页大小必须在1-1000之间");

        try {
            LambdaQueryWrapper<DeviceDO> queryWrapper = sqlite ? DevicePageProjection.sqlite() : new LambdaQueryWrapper<>();

            if (query != null) {
                queryWrapper.eq(query.getId() != null, DeviceDO::getId, query.getId())
                    .eq(query.getDeviceId() != null, DeviceDO::getDeviceId, query.getDeviceId())
                    .like(query.getName() != null, DeviceDO::getName, query.getName())
                    .eq(query.getStatus() != null, DeviceDO::getStatus, query.getStatus())
                    .eq(query.getType() != null, DeviceDO::getType, query.getType())
                    .like(query.getIp() != null, DeviceDO::getIp, query.getIp())
                    .eq(query.getServerIp() != null, DeviceDO::getServerIp, query.getServerIp());
                if (sqlite) {
                    applySqliteTimeRange(queryWrapper, "keepalive_time", query.getKeepaliveTimeStart(), query.getKeepaliveTimeEnd());
                    applySqliteTimeRange(queryWrapper, "register_time", query.getRegisterTimeStart(), query.getRegisterTimeEnd());
                } else {
                    queryWrapper.ge(query.getKeepaliveTimeStart() != null, DeviceDO::getKeepaliveTime, query.getKeepaliveTimeStart())
                        .le(query.getKeepaliveTimeEnd() != null, DeviceDO::getKeepaliveTime, query.getKeepaliveTimeEnd())
                        .ge(query.getRegisterTimeStart() != null, DeviceDO::getRegisterTime, query.getRegisterTimeStart())
                        .le(query.getRegisterTimeEnd() != null, DeviceDO::getRegisterTime, query.getRegisterTimeEnd());
                }
            }

            queryWrapper.orderByDesc(DeviceDO::getCreateTime).orderByAsc(DeviceDO::getId);

            Page<DeviceDO> pageQuery = new Page<>(page, size);
            Page<DeviceDO> doPage = deviceService.page(pageQuery, queryWrapper);

            Page<DeviceDTO> dtoPage = new Page<>(page, size);
            dtoPage.setTotal(doPage.getTotal());
            dtoPage.setPages(doPage.getPages());
            dtoPage.setCurrent(doPage.getCurrent());
            dtoPage.setSize(doPage.getSize());
            dtoPage.setRecords(deviceAssembler.toDeviceDTOList(doPage.getRecords()));

            return dtoPage;
        } catch (Exception e) {
            log.error("多条件分页查询设备失败 - 错误: {}", e.getMessage(), e);
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
        }
    }

    // SQLite 的 CURRENT_TIMESTAMP 用空格，JDBC 绑定 LocalDateTime 用 T。只统一分隔符，避免日期函数舍入亚毫秒。
    private static void applySqliteTimeRange(LambdaQueryWrapper<DeviceDO> wrapper, String column,
                                             LocalDateTime start, LocalDateTime end) {
        String time = "replace(" + column + ", ' ', 'T')";
        if (start != null) {
            wrapper.apply(time + " >= {0}", start.truncatedTo(ChronoUnit.MILLIS));
        }
        if (end != null) {
            // VO 截断到毫秒，下一毫秒之前的所有记录都属于包含的结束毫秒。
            wrapper.apply(time + " < {0}", end.truncatedTo(ChronoUnit.MILLIS).plus(1, ChronoUnit.MILLIS));
        }
    }

    // ================================
    // Phase 2a：心跳定向更新 + 单调写
    // ================================

    /**
     * 心跳/在线态轻量定向更新（Phase 2a：修 P3 写放大 + H3 单调性）。
     * <p>
     * 不读整行、不整行 UPDATE、不连坐列表缓存。仅对 status / keepaliveTime 两列做单条定向 UPDATE，
     * 命中 device_id 唯一索引。keepaliveTime 走<b>单调条件</b>（仅当传入时间戳比库里新才更新），
     * 防 UDP/跨节点乱序回灌——这是跨节点漂移下的唯一正确性保证（红线 3）。
     * </p>
     * <p>
     * ⚠️ 单调条件只管 keepaliveTime 这种自愈字段；离线终态请走 {@link #patchOfflineTerminal(String)}，
     * 终态不可被"时间戳更旧"挡住。
     * </p>
     *
     * @param deviceId      设备国标 ID
     * @param status        在线态（{@code DeviceConstant.Status} ONLINE/OFFLINE），可空表示不更新
     * @param keepaliveTime 心跳时间戳，可空表示不更新；非空时受单调条件保护
     */
    public void patchLiveness(String deviceId, Integer status, LocalDateTime keepaliveTime) {
        Assert.hasText(deviceId, "设备ID不能为空");

        if (updateLiveness(deviceId, status, keepaliveTime)) {
            clearCoalesceCache(deviceId);
            clearCache(null, deviceId, null);
        }
    }

    private boolean updateLiveness(String deviceId, Integer status, LocalDateTime keepaliveTime) {
        LambdaUpdateWrapper<DeviceDO> uw = new LambdaUpdateWrapper<>();
        uw.eq(DeviceDO::getDeviceId, deviceId)
            .set(status != null, DeviceDO::getStatus, status)
            .set(keepaliveTime != null, DeviceDO::getKeepaliveTime, keepaliveTime)
            .set(DeviceDO::getUpdateTime, LocalDateTime.now())
            // 单调条件：仅当传入时间戳比库里新才更新（防 UDP/跨节点乱序回灌）
            .and(keepaliveTime != null, w -> w
                .isNull(DeviceDO::getKeepaliveTime)
                .or().lt(DeviceDO::getKeepaliveTime, keepaliveTime));

        boolean updated = deviceService.update(uw);
        if (!updated) {
            log.debug("patchLiveness 未更新任何记录（设备不存在或被单调条件挡下）- deviceId: {}, keepaliveTime: {}",
                deviceId, keepaliveTime);
        }
        return updated;
    }

    /**
     * 首次心跳、超窗或状态切换时尝试单调写入，只有实际更新才开启窗口并续期路由。
     * 同一设备在窗口内只推进本地心跳，设备缓存失效后由 {@link #getDtoByDeviceId} 回填。
     *
     * @param deviceId      设备国标 ID
     * @param status        设备状态（可选，一般为 ONLINE）
     * @param keepaliveTime 心跳时间
     */
    public void patchLivenessWithCoalesce(String deviceId, Integer status, LocalDateTime keepaliveTime) {
        Assert.hasText(deviceId, "设备ID不能为空");
        Assert.notNull(keepaliveTime, "心跳时间不能为空");

        HeartbeatWindow current;
        while ((current = heartbeatWindows.get(deviceId)) != null) {
            // 即使窗口刚过期，迟到心跳也可能比库中新、比已合并的心跳旧。
            if (!keepaliveTime.isAfter(current.latest())) {
                return;
            }
            if (System.currentTimeMillis() - current.persistedAtMs() >= coalesceWindowMs
                || (status != null && !status.equals(current.status()))) {
                break;
            }
            HeartbeatWindow merged = new HeartbeatWindow(current.persistedAtMs(), current.status(), keepaliveTime);
            if (heartbeatWindows.replace(deviceId, current, merged)) {
                clearCache(null, deviceId, null);
                return;
            }
        }

        if (!updateLiveness(deviceId, status, keepaliveTime)) {
            return;
        }
        HeartbeatWindow persisted = new HeartbeatWindow(System.currentTimeMillis(), status, keepaliveTime);
        heartbeatWindows.merge(deviceId, persisted, (old, next) -> old.latest().isAfter(next.latest()) ? old : next);
        clearCache(null, deviceId, null);
        if (deviceNodeRouteService != null) {
            deviceNodeRouteService.renewDevice(deviceId);
        }
    }

    /**
     * 清理心跳合并缓存（节点本地）。
     * <p>
     * 用于重启兜底：设备下线/注销时调用，避免沿用之前的窗口与可见时间。
     * </p>
     *
     * @param deviceId 设备国标 ID
     */
    public void clearCoalesceCache(String deviceId) {
        if (deviceId != null && heartbeatWindows.remove(deviceId) != null) {
            log.debug("已清理心跳合并缓存 - deviceId: {}", deviceId);
        }
    }

    /**
     * 设备离线终态写入（Phase 2a：终态优先，无单调条件）。
     * <p>
     * 离线属强一致终态，<b>不加单调条件</b>——终态不可被"时间戳更旧"挡住。
     * 由设备主动注销 / Offline 事件触发时调用，强制写 OFFLINE 并精确 evict 缓存。
     * </p>
     *
     * @param deviceId 设备国标 ID
     */
    public void patchOfflineTerminal(String deviceId) {
        Assert.hasText(deviceId, "设备ID不能为空");

        LambdaUpdateWrapper<DeviceDO> uw = new LambdaUpdateWrapper<>();
        uw.eq(DeviceDO::getDeviceId, deviceId)
            .set(DeviceDO::getStatus, DeviceConstant.Status.OFFLINE)
            .set(DeviceDO::getUpdateTime, LocalDateTime.now());

        boolean updated = deviceService.update(uw);
        if (updated) {
            clearCoalesceCache(deviceId);
            clearCache(null, deviceId, null);
        } else {
            log.debug("patchOfflineTerminal 未更新任何记录（设备不存在）- deviceId: {}", deviceId);
        }
    }

    // ================================
    // 统一缓存清理模板方法
    // ================================

    private void clearAfterUpdate(DeviceDO existing, DeviceDO patch) {
        if (patch.getStatus() != null && !patch.getStatus().equals(existing.getStatus())) {
            clearCoalesceCache(existing.getDeviceId());
        }
        // 局部更新省略设备编号时，保留该设备的合并窗口。
        String deviceId = patch.getDeviceId() == null ? existing.getDeviceId() : patch.getDeviceId();
        clearCache(existing.getId(), existing.getDeviceId(), deviceId);
    }

    /** 同一事务内的关联资产写入复用设备缓存双删。回滚不影响已有缓存。 */
    void invalidateAfterCommit(Long id, String oldDeviceId, String newDeviceId) {
        afterCommit(() -> clearCache(id, oldDeviceId, newDeviceId));
    }

    /** 登记存在而资产已缺失时，只从匹配的旧缓存补取需要失效的主键。 */
    void invalidateMissingAssetAfterCommit(String deviceId, int type) {
        afterCommit(() -> {
            Long id = null;
            try {
                var cache = cacheManager.getCache(DeviceCacheKey.CACHE_NAME);
                DeviceDTO cached = cache == null ? null : cache.get(DeviceCacheKey.byDeviceId(deviceId), DeviceDTO.class);
                if (cached != null) {
                    if (!deviceId.equals(cached.getDeviceId()) || !Objects.equals(type, cached.getType())) {
                        return;
                    }
                    id = cached.getId();
                }
            } catch (RuntimeException failure) {
                log.warn("读取已删除资产的缓存主键失败，仍按设备编号失效", failure);
            }
            clearCache(id, deviceId, null);
        });
    }

    private static void evictAfterWrite(boolean deferEviction, Runnable eviction) {
        if (deferEviction) {
            afterCommit(eviction);
        } else {
            eviction.run();
        }
    }

    private static void afterCommit(Runnable eviction) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            eviction.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                eviction.run();
            }
        });
    }

    /**
     * 统一缓存清理模板方法（Phase 1：精确 evict，去 cache.clear()）
     * <p>
     * 通过 {@link DeviceCacheKey} 统一 key 生成，与 {@code @Cacheable} 写入 key 一致，
     * 杜绝旧代码"裸 id + do:/dto: 前缀"三套 key 互不命中的脏读根因（P2），
     * 且不再 {@code cache.clear()} 连坐整个缓存区（P1）。列表缓存独立、靠短 TTL 自然失效。
     * </p>
     */
    private void clearCache(Long id, String oldDeviceId, String newDeviceId) {
        // 新增、删除或更换编号时一并清理本地窗口。心跳自身的缓存失效不携带主键。
        if (id != null && !Objects.equals(oldDeviceId, newDeviceId)) {
            clearCoalesceCache(oldDeviceId);
            clearCoalesceCache(newDeviceId);
        }
        try {
            Optional.ofNullable(cacheManager.getCache(DeviceCacheKey.CACHE_NAME))
                .ifPresent(cache -> {
                    if (id != null) {
                        evictDeviceKey(cache, DeviceCacheKey.byId(id));
                    }
                    if (oldDeviceId != null) {
                        evictDeviceKey(cache, DeviceCacheKey.byDeviceId(oldDeviceId));
                    }
                    if (newDeviceId != null && !newDeviceId.equals(oldDeviceId)) {
                        evictDeviceKey(cache, DeviceCacheKey.byDeviceId(newDeviceId));
                    }
                });
        } catch (Exception e) {
            log.warn("缓存清理异常，但不影响业务流程: {}", e.getMessage());
        }
    }

    private void evictDeviceKey(Cache cache, String key) {
        try {
            cache.evict(key);
        } catch (RuntimeException e) {
            // 单键失败时仍投递该键的延迟任务，并继续处理本次变更的其他键。
            log.warn("设备缓存即时失效失败，继续尝试延迟失效", e);
        }
        scheduleDelayedEvict(DeviceCacheKey.CACHE_NAME, key);
    }

    // ================================
    // Phase 1: 延迟双删
    // ================================

    /** 获取 DelayedCacheEviction（懒初始化，Redis 不可用时为 null）。 */
    private DelayedCacheEviction eviction() {
        if (delayedEviction == null && stringRedisTemplate != null) {
            delayedEviction = new DelayedCacheEviction(stringRedisTemplate, cacheManager);
        }
        return delayedEviction;
    }

    private void scheduleDelayedEvict(String cacheName, String key) {
        DelayedCacheEviction e = eviction();
        if (e != null) {
            e.scheduleEvict(cacheName, key);
        }
    }

    /**
     * 延迟双删扫描器：每 200ms 取出到期的 evict 任务并执行（修 A4）。
     * {@code @EnableScheduling} 已在 ApplicationWeb 上声明。
     */
    @Scheduled(fixedDelay = 200)
    @ConditionalOnProperty(name = "spring.cache.type", havingValue = "redis")
    public void drainDelayedEvictions() {
        DelayedCacheEviction e = eviction();
        if (e != null) {
            e.drainDue(System.currentTimeMillis());
        }
    }

    // ================================
    // Controller层兼容方法
    // ================================

    /**
     * 创建设备 - 兼容原Controller接口
     * 委托给标准的add方法
     */
    @Transactional(rollbackFor = Exception.class)
    public Long createDevice(DeviceDTO deviceDTO) {
        return add(deviceDTO);
    }

    /**
     * 更新设备 - 兼容原Controller接口
     * 委托给标准的updateById方法
     */
    @Transactional(rollbackFor = Exception.class)
    public Long updateDevice(DeviceDTO deviceDTO) {
        Assert.notNull(deviceDTO, "设备信息不能为空");
        Assert.notNull(deviceDTO.getId(), "设备ID不能为空");

        return updateById(deviceDTO.getId(), deviceDTO);
    }

    /**
     * 保存或更新设备 - 兼容原Controller接口
     * 智能判断是创建还是更新
     */
    @Transactional(rollbackFor = Exception.class)
    public Long saveOrUpdate(DeviceDTO deviceDTO) {
        return saveOrUpdate(deviceDTO, false);
    }

    /** REGISTER 不携带设备种类。按同一写事务内的资产决定种类，提交前复核其接入会话。 */
    @Transactional(rollbackFor = Exception.class)
    public Long saveGbRegistration(DeviceDTO deviceDTO, BooleanSupplier currentSession) {
        requireCurrentRegistration(currentSession);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                requireCurrentRegistration(currentSession);
            }
        });
        return saveOrUpdate(deviceDTO, true);
    }

    private static void requireCurrentRegistration(BooleanSupplier currentSession) {
        if (!currentSession.getAsBoolean()) {
            throw new ServiceException("设备注册会话已失效");
        }
    }

    private Long saveOrUpdate(DeviceDTO deviceDTO, boolean gbRegistration) {
        Assert.notNull(deviceDTO, "设备信息不能为空");
        Assert.hasText(deviceDTO.getDeviceId(), "设备ID不能为空");

        // 检查设备是否已存在
        DeviceDTO queryDTO = new DeviceDTO();
        queryDTO.setDeviceId(deviceDTO.getDeviceId());
        DeviceDTO existingDevice = get(queryDTO);

        if (gbRegistration) {
            Integer existingType = existingDevice == null ? null : existingDevice.getType();
            deviceDTO.setType(DeviceAgreementEnum.GB28181_NVR.getType().equals(existingType)
                ? existingType : DeviceAgreementEnum.GB28181_IPC.getType());
        }

        log.debug("saveOrUpdate - 检查设备是否存在: deviceId={}, existingDevice={}, newTransport={}",
            deviceDTO.getDeviceId(), existingDevice != null ? existingDevice.getId() : "null",
            deviceDTO.getExtendInfo() != null ? deviceDTO.getExtendInfo().getTransport() : "null");

        if (existingDevice != null) {
            // 设备存在，更新设备 - 合并 extendInfo 避免覆盖现有字段
            DeviceDTO.ExtendInfo existingExtend = existingDevice.getExtendInfo();
            DeviceDTO.ExtendInfo newExtend = deviceDTO.getExtendInfo();

            log.debug("saveOrUpdate - 更新模式: deviceId={}, existingTransport={}, newTransport={}",
                deviceDTO.getDeviceId(),
                existingExtend != null ? existingExtend.getTransport() : "null",
                newExtend != null ? newExtend.getTransport() : "null");

            // 如果现有设备没有 extendInfo，使用新的
            if (existingExtend == null) {
                existingExtend = newExtend != null ? newExtend : new DeviceDTO.ExtendInfo();
            } else if (newExtend != null) {
                // 两者都存在时进行合并
                log.debug("saveOrUpdate - 合并前: existingTransport={}, newTransport={}",
                    existingExtend.getTransport(), newExtend.getTransport());

                // 选择性合并：新值非空则更新，否则保留现有值
                if (newExtend.getTransport() != null) {
                    existingExtend.setTransport(newExtend.getTransport());
                }
                if (newExtend.getExpires() > 0) {
                    existingExtend.setExpires(newExtend.getExpires());
                }
                if (newExtend.getStreamMode() != null) {
                    existingExtend.setStreamMode(newExtend.getStreamMode());
                }
                if (newExtend.getCharset() != null) {
                    existingExtend.setCharset(newExtend.getCharset());
                }
                if (newExtend.getPassword() != null) {
                    existingExtend.setPassword(newExtend.getPassword());
                }
                if (newExtend.getSerialNumber() != null) {
                    existingExtend.setSerialNumber(newExtend.getSerialNumber());
                }
                if (newExtend.getDeviceInfo() != null) {
                    existingExtend.setDeviceInfo(newExtend.getDeviceInfo());
                }
                // 设备响应快照字段：非空时更新
                if (newExtend.getDeviceStatus() != null) {
                    existingExtend.setDeviceStatus(newExtend.getDeviceStatus());
                }
                if (newExtend.getPtzPosition() != null) {
                    existingExtend.setPtzPosition(newExtend.getPtzPosition());
                }
                if (newExtend.getPresets() != null) {
                    existingExtend.setPresets(newExtend.getPresets());
                }
                if (newExtend.getConfig() != null) {
                    existingExtend.setConfig(newExtend.getConfig());
                }
                if (newExtend.getConfigDownload() != null) {
                    existingExtend.setConfigDownload(newExtend.getConfigDownload());
                }

                log.debug("saveOrUpdate - 合并后: transport={}", existingExtend.getTransport());
            }

            // 使用合并后的 extendInfo
            deviceDTO.setExtendInfo(existingExtend);

            Long result = updateById(existingDevice.getId(), deviceDTO, gbRegistration);
            log.debug("saveOrUpdate - 更新设备完成: deviceId={}, result={}",
                deviceDTO.getDeviceId(), result);
            return result;
        } else {
            // 设备不存在，创建新设备
            log.debug("saveOrUpdate - 创建新设备: deviceId={}, transport={}",
                deviceDTO.getDeviceId(),
                deviceDTO.getExtendInfo() != null ? deviceDTO.getExtendInfo().getTransport() : "null");
            Long result = add(deviceDTO, gbRegistration);
            log.debug("saveOrUpdate - 创建设备完成: deviceId={}, result={}",
                deviceDTO.getDeviceId(), result);
            return result;
        }
    }

    /** 只写入设备信息快照。名称为空时按原值条件回填，避免覆盖并发的人工改名。 */
    @Transactional(rollbackFor = Exception.class)
    public Long updateReportedInfo(DeviceDTO current, String reportedName) {
        String name = reportedName == null ? "" : reportedName.strip();
        String previous = current.getName();
        if ((previous == null || previous.isBlank()) && !name.isEmpty() && name.length() <= 255) {
            deviceService.update(new LambdaUpdateWrapper<DeviceDO>()
                .eq(DeviceDO::getId, current.getId())
                .eq(DeviceDO::getDeviceId, current.getDeviceId())
                .isNull(previous == null, DeviceDO::getName)
                .eq(previous != null, DeviceDO::getName, previous)
                .set(DeviceDO::getName, name));
        }
        DeviceDTO patch = new DeviceDTO();
        patch.setExtendInfo(current.getExtendInfo());
        return updateById(current.getId(), patch, true);
    }

    /**
     * 合并回填设备扩展信息（S3 入站响应回填）。
     *
     * <p>
     * 读现有 extend → 对 ExtendInfo 执行 patch → 写回，避免覆盖整个 extend。
     * 入站事件在 EventShard 单线程槽执行，同一 deviceId 串行，读-改-写无并发风险、无需加锁。
     * 走统一入口 {@link #saveOrUpdate(DeviceDTO)} 触发缓存清理。
     * </p>
     *
     * @param deviceId 设备国标 ID
     * @param patch    对 ExtendInfo 的修改动作
     */
    public void patchExtendInfo(String deviceId, java.util.function.Consumer<DeviceDTO.ExtendInfo> patch) {
        Assert.hasText(deviceId, "设备ID不能为空");
        if (patch == null) {
            return;
        }
        DeviceDTO dto = getDtoByDeviceId(deviceId);
        if (dto == null) {
            log.warn("patchExtendInfo 跳过：设备不存在 deviceId={}", deviceId);
            return;
        }
        DeviceDTO.ExtendInfo ext = dto.getExtendInfo() != null ? dto.getExtendInfo() : new DeviceDTO.ExtendInfo();
        patch.accept(ext);
        dto.setExtendInfo(ext);
        saveOrUpdate(dto);
    }

    /**
     * 删除设备 - 兼容原Controller接口
     * 委托给标准的deleteOne方法
     */
    @Transactional(rollbackFor = Exception.class)
    public Boolean deleteDevice(String deviceId) {
        Assert.hasText(deviceId, "设备ID不能为空");

        DeviceDTO deleteDTO = new DeviceDTO();
        deleteDTO.setDeviceId(deviceId);
        return deleteOne(deleteDTO);
    }

    /**
     * 更新设备状态 - 兼容原Controller接口
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateStatus(String deviceId, int status) {
        Assert.hasText(deviceId, "设备ID不能为空");

        DeviceDTO queryDTO = new DeviceDTO();
        queryDTO.setDeviceId(deviceId);
        DeviceDTO existingDevice = get(queryDTO);

        if (existingDevice == null) {
            throw new ServiceException(ServiceExceptionEnum.DEVICE_NOT_FOUND, "设备不存在: " + deviceId);
        }

        DeviceDTO updateDTO = new DeviceDTO();
        updateDTO.setStatus(status);

        updateById(existingDevice.getId(), updateDTO);
    }

    // ================================
    // 设备查询
    // ================================

    /** 直接读取持久化状态，不叠加缓存中的心跳窗口。 */
    public DeviceDTO getByDeviceId(String deviceId) {
        Assert.hasText(deviceId, "设备ID不能为空");
        DeviceDTO queryDTO = new DeviceDTO();
        queryDTO.setDeviceId(deviceId);
        return get(queryDTO);
    }

    @Cacheable(value = DeviceCacheKey.CACHE_NAME, key = "T(io.github.lunasaw.voglander.manager.cache.DeviceCacheKey).byDeviceId(#deviceId)", unless = "#result == null")
    public DeviceDTO getDtoByDeviceId(String deviceId) {
        DeviceDTO queryDTO = new DeviceDTO();
        queryDTO.setDeviceId(deviceId);
        DeviceDTO device = get(queryDTO);
        // 延迟双删后也从当前记录回填，只补心跳时间，不用旧 DTO 重建已删除或下线的设备。
        HeartbeatWindow window = deviceId == null ? null : heartbeatWindows.get(deviceId);
        if (device != null && window != null && (window.status() == null || window.status().equals(device.getStatus()))
            && (device.getKeepaliveTime() == null || window.latest().isAfter(device.getKeepaliveTime()))) {
            device.setKeepaliveTime(window.latest());
        }
        return device;
    }

    public DeviceDTO getDeviceDTOById(Long id) {
        DeviceDTO queryDTO = new DeviceDTO();
        queryDTO.setId(id);
        return get(queryDTO);
    }

    public List<DeviceDTO> listDeviceDTO(DeviceDTO queryDTO) {
        try {
            return deviceAssembler.toDeviceDTOList(deviceService.list(deviceQuery(queryDTO)));
        } catch (Exception e) {
            log.error("查询设备列表失败", e);
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, e.getMessage());
        }
    }

    public Page<DeviceDTO> pageQuerySimple(int page, int size) {
        return getPage(new DeviceDTO(), page, size);
    }

    public Page<DeviceDTO> pageQuery(int page, int size, DeviceExactQuery query) {
        if (query == null) {
            return pageQuerySimple(page, size);
        }
        return queryDevicePage(exactConditions(query).orderByDesc(DeviceDO::getCreateTime), page, size);
    }

    public long count() {
        return deviceService.count();
    }

    /** Count devices by the persisted online flag for monitoring snapshots. */
    public long countByStatus(Integer status) {
        return deviceService.count(new LambdaQueryWrapper<DeviceDO>()
            .eq(status != null, DeviceDO::getStatus, status));
    }

    public long count(DeviceExactQuery query) {
        return deviceService.count(exactConditions(query));
    }

    private LambdaQueryWrapper<DeviceDO> exactConditions(DeviceExactQuery query) {
        DeviceDTO filter = query.getEntity();
        return new LambdaQueryWrapper<DeviceDO>()
            .eq(filter.getId() != null, DeviceDO::getId, filter.getId())
            .eq(filter.getCreateTime() != null, DeviceDO::getCreateTime, filter.getCreateTime())
            .eq(filter.getUpdateTime() != null, DeviceDO::getUpdateTime, filter.getUpdateTime())
            .eq(filter.getDeviceId() != null, DeviceDO::getDeviceId, filter.getDeviceId())
            .eq(filter.getStatus() != null, DeviceDO::getStatus, filter.getStatus())
            .eq(filter.getName() != null, DeviceDO::getName, filter.getName())
            .eq(filter.getIp() != null, DeviceDO::getIp, filter.getIp())
            .eq(filter.getPort() != null, DeviceDO::getPort, filter.getPort())
            .eq(filter.getRegisterTime() != null, DeviceDO::getRegisterTime, filter.getRegisterTime())
            .eq(filter.getKeepaliveTime() != null, DeviceDO::getKeepaliveTime, filter.getKeepaliveTime())
            .eq(filter.getServerIp() != null, DeviceDO::getServerIp, filter.getServerIp())
            .eq(filter.getType() != null, DeviceDO::getType, filter.getType())
            .eq(filter.getExtend() != null, DeviceDO::getExtend, filter.getExtend());
    }

    List<DeviceDO> list() {
        return deviceService.list();
    }

    // ================================
    // 批量操作兼容方法
    // ================================

    /**
     * 批量创建设备 - 兼容原Controller接口
     */
    @Transactional(rollbackFor = Exception.class)
    public int batchCreateDevice(List<DeviceDTO> deviceDTOList) {
        if (deviceDTOList == null || deviceDTOList.isEmpty()) {
            return 0;
        }

        int successCount = 0;
        for (DeviceDTO deviceDTO : deviceDTOList) {
            try {
                add(deviceDTO);
                successCount++;
            } catch (Exception e) {
                log.error("批量创建设备失败，deviceId: {}, error: {}", deviceDTO.getDeviceId(), e.getMessage());
            }
        }

        log.info("批量创建设备完成，成功创建: {} 个设备，总计: {} 个", successCount, deviceDTOList.size());
        return successCount;
    }

    /**
     * 批量更新设备 - 兼容原Controller接口
     */
    public int batchUpdateDevice(List<DeviceDTO> deviceDTOList) {
        if (deviceDTOList == null || deviceDTOList.isEmpty()) {
            return 0;
        }

        int successCount = 0;
        for (DeviceDTO deviceDTO : deviceDTOList) {
            try {
                if (deviceDTO.getId() != null) {
                    updateById(deviceDTO.getId(), deviceDTO);
                    successCount++;
                }
            } catch (Exception e) {
                log.error("批量更新设备失败，ID: {}, error: {}", deviceDTO.getId(), e.getMessage());
            }
        }

        return successCount;
    }

    // 通用设备入口专用。空结果表示本次写事务命中登记，外层保留各自的拒绝消息。
    public Optional<Long> createUnregistered(DeviceDTO device) {
        var guard = registrations.getObject();
        return guard.write(transaction -> {
            var access = guard.lockWrites(Collections.singletonList(device));
            return access.registered() ? Optional.empty() : Optional.of(add(device, true));
        });
    }

    public Optional<Long> updateUnregistered(DeviceDTO device) {
        var guard = registrations.getObject();
        return guard.write(transaction -> {
            var access = guard.lockWrites(Collections.singletonList(device));
            if (access.registered()) {
                return Optional.empty();
            }
            Assert.notNull(device, "设备信息不能为空");
            Assert.notNull(device.getId(), "设备ID不能为空");
            if (!access.existing().contains(device.getId())) {
                throw new ServiceException(ServiceExceptionEnum.DEVICE_NOT_FOUND, "设备不存在，ID: " + device.getId());
            }
            return Optional.of(updateById(device.getId(), device, true));
        });
    }

    public Optional<Integer> batchCreateUnregistered(List<DeviceDTO> changes) {
        var guard = registrations.getObject();
        return guard.write(transaction -> {
            var access = guard.lockWrites(changes);
            return access.registered() ? Optional.empty() : Optional.of(writeBatch(transaction, changes, true));
        });
    }

    public Optional<Integer> batchUpdateUnregistered(List<DeviceDTO> changes) {
        var guard = registrations.getObject();
        return guard.write(transaction -> {
            var access = guard.lockWrites(changes);
            if (access.registered()) {
                return Optional.empty();
            }
            // 锁定时不存在的主键不能在之后被重新定位到新登记的资产。
            List<DeviceDTO> existing = changes.stream()
                .filter(change -> change.getId() != null && access.existing().contains(change.getId())).toList();
            return Optional.of(writeBatch(transaction, existing, false));
        });
    }

    private int writeBatch(TransactionStatus transaction, List<DeviceDTO> changes, boolean create) {
        // 已通过整批登记检查。普通请求仍逐项计数，用保存点隔离单项失败，避免 PostgreSQL 中止后续项。
        int successes = 0;
        for (DeviceDTO device : changes) {
            var point = transaction.createSavepoint();
            try {
                if (create) {
                    add(device, true);
                } else {
                    updateById(device.getId(), device, true);
                }
                successes++;
            } catch (RuntimeException failure) {
                // 死锁可能已回滚整个事务，不能继续计数或让失效的保存点掩盖驱动错误。
                if (failure instanceof PessimisticLockingFailureException
                    || failure.getCause() instanceof PessimisticLockingFailureException) {
                    throw failure;
                }
                try {
                    transaction.rollbackToSavepoint(point);
                    transaction.releaseSavepoint(point);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                    throw failure;
                }
                log.error("批量写入设备失败，deviceId: {}", device.getDeviceId(), failure);
                continue;
            }
            transaction.releaseSavepoint(point);
        }
        return successes;
    }

    public Optional<Boolean> deleteUnregistered(Long id) {
        var guard = registrations.getObject();
        return guard.write(transaction -> {
            var access = guard.lockDeletes(Collections.singletonList(id));
            if (access.registered()) {
                return Optional.empty();
            }
            DeviceDTO target = new DeviceDTO();
            target.setId(id);
            return Optional.of(access.existing().contains(id) && deleteOne(target, true));
        });
    }

    public Optional<Boolean> batchDeleteUnregistered(List<Long> ids) {
        var guard = registrations.getObject();
        return guard.write(transaction -> {
            var access = guard.lockDeletes(ids);
            if (access.registered()) {
                return Optional.empty();
            }
            List<Long> existing = ids.stream().filter(Objects::nonNull).filter(access.existing()::contains).toList();
            // 非空批删重试仍成功。锁定时全缺失的主键不再交给 DELETE，避免命中后来新增的资产。
            return Optional.of(existing.isEmpty() ? !ids.isEmpty() : deleteBatchByIds(existing, true));
        });
    }

    private DeviceDO toUpdateRow(DeviceDTO patch) {
        DeviceDO row = deviceAssembler.toDeviceDO(patch);
        if (patch.getExtendInfo() == null) {
            // 创建时沿用 JSON null 文本。局部更新未传扩展时让 MyBatis 跳过该列，保留已登记的序列号和凭据。
            row.setExtend(null);
        }
        return row;
    }

    private void syncEventDeviceRegistration(DeviceDO existing, DeviceDO current) {
        if (eventRegistrations == null || current == null) {
            return;
        }
        String effectiveDeviceId = current.getDeviceId() != null
            ? current.getDeviceId() : (existing != null ? existing.getDeviceId() : null);
        Integer effectiveType = current.getType() != null
            ? current.getType() : (existing != null ? existing.getType() : null);
        String effectiveIp = current.getIp() != null
            ? current.getIp() : (existing != null ? existing.getIp() : null);
        Integer effectivePort = current.getPort() != null
            ? current.getPort() : (existing != null ? existing.getPort() : null);
        String effectiveServerIp = current.getServerIp() != null
            ? current.getServerIp() : (existing != null ? existing.getServerIp() : null);
        String effectiveExtend = hasExtendPayload(current.getExtend())
            ? current.getExtend() : (existing != null ? existing.getExtend() : null);

        String oldProtocol = existing == null ? null : EventAssetIdentity.protocol(existing.getType());
        String newProtocol = EventAssetIdentity.protocol(effectiveType);

        boolean sameAssetKey = existing != null && Objects.equals(existing.getDeviceId(), effectiveDeviceId)
            && Objects.equals(oldProtocol, newProtocol);
        if (existing != null && oldProtocol != null && !sameAssetKey) {
            eventRegistrations.markDeviceDeletedIfConfigured(oldProtocol, existing.getDeviceId());
        }
        if (newProtocol == null || effectiveDeviceId == null) {
            return;
        }
        boolean configured = eventRegistrations.currentSiteId().isPresent();
        if (!configured && !sameAssetKey) {
            return;
        }
        String fp = EventAssetIdentity.deviceFingerprint(
            newProtocol, effectiveType, effectiveIp, effectivePort, effectiveServerIp, effectiveExtend);
        if (sameAssetKey && (!configured || EventRegistrationIdentityManager.PROTOCOL_ONVIF.equals(newProtocol))) {
            String previousFp = EventAssetIdentity.deviceFingerprint(
                oldProtocol, existing.getType(), existing.getIp(), existing.getPort(),
                existing.getServerIp(), existing.getExtend());
            if (!configured) {
                // Only a persisted asset change can invalidate an identity while registration is unavailable.
                if (!Objects.equals(previousFp, fp)) {
                    eventRegistrations.rotateDeviceRegistrationIfConfigured(newProtocol, effectiveDeviceId, fp);
                }
                return;
            }
            if (Objects.equals(previousFp, fp)
                    && eventRegistrations.resolveCurrentEventSource(newProtocol, effectiveDeviceId, null).isPresent()) {
                return;
            }
        }
        eventRegistrations.syncDeviceRegistrationIfConfigured(newProtocol, effectiveDeviceId, fp, null);
    }

    private static boolean hasExtendPayload(String extend) {
        return extend != null && !extend.isBlank() && !"null".equals(extend.trim());
    }

    private void markEventDeviceDeleted(DeviceDO deleted) {
        if (eventRegistrations == null || deleted == null) {
            return;
        }
        String protocol = EventAssetIdentity.protocol(deleted.getType());
        if (protocol != null && deleted.getDeviceId() != null) {
            eventRegistrations.markDeviceDeletedIfConfigured(protocol, deleted.getDeviceId());
        }
    }
}
