package io.github.lunasaw.voglander.manager.manager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.assembler.CascadeAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.service.CascadeChannelService;
import io.github.lunasaw.voglander.repository.cascade.CascadeBindingConflict;
import io.github.lunasaw.voglander.repository.entity.CascadeChannelDO;
import lombok.extern.slf4j.Slf4j;

/**
 * 级联上报通道管理器
 */
@Slf4j
@Component
public class CascadeChannelManager {

    private final CascadeChannelService cascadeChannelService;
    private final TransactionTemplate bindingWrites;

    public CascadeChannelManager(CascadeChannelService cascadeChannelService, PlatformTransactionManager transactions) {
        this.cascadeChannelService = cascadeChannelService;
        this.bindingWrites = new TransactionTemplate(transactions);
        this.bindingWrites.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    }

    @Autowired
    private OnvifDeviceManager onvifDevices;

    @Autowired
    private CascadePlatformManager platforms;

    /** A writable legacy binding does not confer permission to send a downstream command. */
    public DeviceAgreementEnum forwardingTarget(CascadeChannelDTO channel) {
        if (channel == null || !Integer.valueOf(1).equals(channel.getEnabled())
            || !StringUtils.hasText(channel.getLocalDeviceId()) || !StringUtils.hasText(channel.getLocalChannelId())) return null;
        try {
            var target = onvifDevices.cascadeTarget(channel.getLocalDeviceId(), channel.getLocalChannelId());
            if (target.conflict()) return null;
            DeviceAgreementEnum type = DeviceAgreementEnum.getByType(target.type());
            if (target.registered()) return type;
            return type == DeviceAgreementEnum.GB28181_IPC || type == DeviceAgreementEnum.GB28181_NVR ? type : null;
        } catch (DataAccessException failure) {
            log.warn("无法核实级联通道归属: bindingId={}", channel.getId());
            return null;
        }
    }

    // 编辑没有版本条件，重放可能覆盖别人已提交的修改。外层事务也只能由调用方整体重试。
    private synchronized <T> T writeBinding(Supplier<T> operation, boolean retryInsert) {
        if (!retryInsert || hasTransactionContext()) {
            return bindingWrites.execute(status -> operation.get());
        }
        var attempt = new InsertAttempt();
        try {
            return bindingWrites.execute(status -> {
                if (!status.isNewTransaction() || !TransactionSynchronizationManager.isSynchronizationActive()) {
                    return operation.get();
                }
                TransactionSynchronizationManager.registerSynchronization(attempt);
                try {
                    return operation.get();
                } catch (DataAccessException failure) {
                    if (CascadeBindingConflict.isStaleSnapshot(failure)) {
                        attempt.staleSnapshot = failure;
                    }
                    throw failure;
                }
            });
        } catch (DataAccessException failure) {
            // 仅重放业务阶段的原异常。回滚确认且旧事务已清理后，重新检查整批的归属、别名与已绑定项。
            if (failure != attempt.staleSnapshot || !attempt.rolledBack || hasTransactionContext()
                || Thread.currentThread().isInterrupted()) {
                throw failure;
            }
            return bindingWrites.execute(status -> operation.get());
        }
    }

    private static boolean hasTransactionContext() {
        return TransactionSynchronizationManager.isActualTransactionActive()
            || TransactionSynchronizationManager.isSynchronizationActive();
    }

    private static final class InsertAttempt implements TransactionSynchronization {
        private DataAccessException staleSnapshot;
        private boolean rolledBack;

        @Override
        public void afterCompletion(int status) {
            rolledBack = status == STATUS_ROLLED_BACK;
        }
    }

    public Long add(CascadeChannelDTO dto) {
        return writeBinding(() -> insertBinding(dto), true);
    }

    private Long insertBinding(CascadeChannelDTO dto) {
        Assert.notNull(dto, "dto 不能为空");
        Assert.hasText(dto.getPlatformId(), "platformId 不能为空");
        Assert.hasText(dto.getLocalChannelId(), "localChannelId 不能为空");
        /* cascadeChannelId 默认同 localChannelId */
        if (dto.getCascadeChannelId() == null) {
            dto.setCascadeChannelId(dto.getLocalChannelId());
        }
        validateExport(dto.getPlatformId(), dto.getLocalDeviceId(), dto.getLocalChannelId(), dto.getCascadeChannelId(), null);
        CascadeChannelDO doObj = CascadeAssembler.toDO(dto);
        cascadeChannelService.save(doObj);
        return doObj.getId();
    }

    /**
     * 批量绑定级联通道。跳过已有本地通道，编码冲突则整批回滚。
     *
     * @param channels 待绑定通道列表（platformId/localChannelId 必填，cascadeChannelId 缺省=localChannelId）
     * @return 实际新增条数（跳过已存在的不计）
     */
    public int batchBind(List<CascadeChannelDTO> channels) {
        if (channels == null || channels.isEmpty()) {
            return 0;
        }
        return writeBinding(() -> insertNewBindings(channels), true);
    }

    private int insertNewBindings(List<CascadeChannelDTO> channels) {
        int added = 0;
        for (CascadeChannelDTO dto : channels) {
            if (dto == null || dto.getPlatformId() == null || dto.getLocalChannelId() == null) {
                continue;
            }
            CascadeChannelDTO existed = getByPlatformAndChannel(dto.getPlatformId(), dto.getLocalChannelId());
            if (existed != null) {
                continue;
            }
            insertBinding(dto);
            added++;
        }
        return added;
    }

    public CascadeChannelDTO getByPlatformAndChannel(String platformId, String localChannelId) {
        if (platformId == null || localChannelId == null) return null;
        LambdaQueryWrapper<CascadeChannelDO> qw = new LambdaQueryWrapper<>();
        qw.eq(CascadeChannelDO::getPlatformId, platformId)
          .eq(CascadeChannelDO::getLocalChannelId, localChannelId);
        return CascadeAssembler.toDTO(cascadeChannelService.getOne(qw));
    }

    /** 按上级眼中的 cascadeChannelId 查找 */
    public CascadeChannelDTO getByPlatformAndCascadeChannelId(String platformId, String cascadeChannelId) {
        if (platformId == null || cascadeChannelId == null) return null;
        var matches = cascadeChannelService.list(aliasQuery(platformId, cascadeChannelId).last("LIMIT 2"));
        if (matches.size() > 1) {
            log.warn("级联通道编码重复，无法唯一解析: platformId={}, cascadeChannelId={}", platformId, cascadeChannelId);
            return null;
        }
        return matches.isEmpty() ? null : CascadeAssembler.toDTO(matches.get(0));
    }

    public CascadeChannelDTO findBindingForActiveUpper(String platformId, String cascadeChannelId) {
        if (!CascadePlatformManager.isActiveUpper(platforms.getByPlatformId(platformId))) return null;
        return getByPlatformAndCascadeChannelId(platformId, cascadeChannelId);
    }

    private LambdaQueryWrapper<CascadeChannelDO> aliasQuery(String platformId, String alias) {
        return new LambdaQueryWrapper<CascadeChannelDO>()
            .eq(CascadeChannelDO::getPlatformId, platformId)
            .eq(CascadeChannelDO::getCascadeChannelId, alias);
    }

    public List<CascadeChannelDTO> listByPlatformId(String platformId) {
        LambdaQueryWrapper<CascadeChannelDO> qw = new LambdaQueryWrapper<>();
        qw.eq(CascadeChannelDO::getPlatformId, platformId);
        return cascadeChannelService.list(qw).stream().map(CascadeAssembler::toDTO).toList();
    }

    public boolean deleteOne(CascadeChannelDTO dto) {
        Assert.notNull(dto, "dto 不能为空");
        LambdaQueryWrapper<CascadeChannelDO> qw = new LambdaQueryWrapper<>();
        qw.eq(dto.getPlatformId() != null, CascadeChannelDO::getPlatformId, dto.getPlatformId())
          .eq(dto.getLocalChannelId() != null, CascadeChannelDO::getLocalChannelId, dto.getLocalChannelId())
          .eq(dto.getId() != null, CascadeChannelDO::getId, dto.getId());
        return cascadeChannelService.remove(qw);
    }

    public CascadeChannelDTO getById(Long id) {
        if (id == null) return null;
        return CascadeAssembler.toDTO(cascadeChannelService.getById(id));
    }

    public boolean update(CascadeChannelDTO dto) {
        Assert.notNull(dto.getId(), "id 不能为空");
        return writeBinding(() -> updateBinding(dto), false);
    }

    private boolean updateBinding(CascadeChannelDTO dto) {
        CascadeChannelDTO previous = getById(dto.getId());
        if (previous == null) return false;
        var current = onvifDevices.cascadeTarget(previous.getLocalDeviceId(), previous.getLocalChannelId());
        if (current.registered()) {
            Assert.isTrue(dto.getPlatformId() == null || dto.getPlatformId().equals(previous.getPlatformId()), "不能修改 ONVIF 映射的所属上级");
            Assert.isTrue(dto.getLocalDeviceId() == null || dto.getLocalDeviceId().equals(previous.getLocalDeviceId()), "不能修改 ONVIF 映射的本地设备");
            Assert.isTrue(dto.getLocalChannelId() == null || dto.getLocalChannelId().equals(previous.getLocalChannelId()), "不能修改 ONVIF 映射的本地通道");
        }
        String alias = dto.getCascadeChannelId() == null ? previous.getCascadeChannelId() : dto.getCascadeChannelId();
        // The persistence mapping keeps all three identity fields immutable.
        validateExport(previous.getPlatformId(), previous.getLocalDeviceId(), alias, previous.getId(), current);
        CascadeChannelDO update = CascadeAssembler.toDO(dto);
        update.setPlatformId(previous.getPlatformId());
        update.setCreateTime(null);
        update.setUpdateTime(LocalDateTime.now());
        return cascadeChannelService.updateById(update);
    }

    private void validateExport(String upper, String device, String channel, String alias, Long id) {
        validateExport(upper, device, alias, id, onvifDevices.cascadeTarget(device, channel));
    }

    private void validateExport(String upper, String device, String alias, Long id, OnvifDeviceManager.CascadeTarget target) {
        Assert.isTrue(!target.conflict() && (!StringUtils.hasText(device) || target.type() != null),
            "请选择已纳管的 ONVIF 默认通道");
        if (target.registered()) {
            Assert.isTrue(alias != null && alias.matches("[0-9]{20}"), "ONVIF 级联通道编码必须为 20 位国标数字");
        }
        var conflicts = aliasQuery(upper, alias).ne(id != null, CascadeChannelDO::getId, id);
        Assert.isTrue(cascadeChannelService.count(conflicts) == 0, "该上级平台已使用此级联通道编码");
    }

    public boolean delete(Long id) {
        Assert.notNull(id, "id 不能为空");
        return cascadeChannelService.removeById(id);
    }

    public Page<CascadeChannelDTO> getPage(CascadeChannelDTO query, int page, int size) {
        LambdaQueryWrapper<CascadeChannelDO> qw = new LambdaQueryWrapper<>();
        if (query != null) {
            qw.eq(query.getPlatformId() != null, CascadeChannelDO::getPlatformId, query.getPlatformId());
            qw.eq(query.getLocalDeviceId() != null, CascadeChannelDO::getLocalDeviceId, query.getLocalDeviceId());
            qw.eq(query.getLocalChannelId() != null, CascadeChannelDO::getLocalChannelId, query.getLocalChannelId());
            qw.eq(query.getCascadeChannelId() != null, CascadeChannelDO::getCascadeChannelId, query.getCascadeChannelId());
        }
        qw.orderByDesc(CascadeChannelDO::getCreateTime);
        Page<CascadeChannelDO> doPage = cascadeChannelService.page(new Page<>(page, size), qw);
        Page<CascadeChannelDTO> result = new Page<>(doPage.getCurrent(), doPage.getSize(), doPage.getTotal());
        result.setRecords(doPage.getRecords().stream().map(CascadeAssembler::toDTO).collect(java.util.stream.Collectors.toList()));
        return result;
    }
}
