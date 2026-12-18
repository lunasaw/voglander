package io.github.lunasaw.voglander.manager.manager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;

/** 通用写入口在执行任何一项前，统一核对当前资产及拟写入的业务键。 */
@Component
@lombok.extern.slf4j.Slf4j
public class DeviceRegistrationManager {
    private static final int BATCH_SIZE = 400;
    private final DeviceRegistrationStore store;
    private final DeviceService devices;

    @Autowired
    private PlatformTransactionManager transactionManager;

    DeviceRegistrationManager(DeviceRegistrationStore store, DeviceService devices) {
        this.devices = devices;
        this.store = store;
    }

    // 仅通用写入口使用。外层事务的提交与回滚由调用者决定，不能在其中重放局部操作。
    <T> T write(TransactionCallback<T> operation) {
        var template = new TransactionTemplate(transactionManager);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return template.execute(operation);
        }
        var attempt = new WriteAttempt();
        try {
            return template.execute(status -> {
                if (!status.isNewTransaction() || !TransactionSynchronizationManager.isSynchronizationActive()) {
                    return operation.doInTransaction(status);
                }
                TransactionSynchronizationManager.registerSynchronization(attempt);
                try {
                    return operation.doInTransaction(status);
                } catch (RuntimeException failure) {
                    if (store.mysqlDeadlock(failure)) {
                        attempt.deadlock = failure;
                    }
                    throw failure;
                }
            });
        } catch (RuntimeException failure) {
            // 只重试一次，必须是业务阶段的原异常，且已收到原事务完整回滚的通知。
            if (failure != attempt.deadlock || !attempt.rolledBack || Thread.currentThread().isInterrupted()) {
                throw failure;
            }
            log.warn("通用设备写入发生 MySQL 死锁，原事务已回滚，重新检查登记并重试整笔写入", failure);
            return template.execute(operation);
        }
    }

    private static final class WriteAttempt implements TransactionSynchronization {
        private RuntimeException deadlock;
        private boolean rolledBack;

        @Override
        public void afterCompletion(int status) {
            rolledBack = status == STATUS_ROLLED_BACK;
        }
    }

    public boolean containsRegisteredWrite(List<DeviceDTO> changes) {
        return registered(ids(changes), keys(changes));
    }

    public boolean containsRegisteredAsset(List<Long> ids) {
        return registered(ids, new ArrayList<>());
    }

    private static List<Long> ids(List<DeviceDTO> changes) {
        return changes.stream().filter(Objects::nonNull).map(DeviceDTO::getId).filter(Objects::nonNull).toList();
    }

    private static List<String> keys(List<DeviceDTO> changes) {
        List<String> keys = new ArrayList<>();
        for (DeviceDTO change : changes) {
            if (change != null && change.getDeviceId() != null) {
                keys.add(change.getDeviceId());
            }
        }
        return keys;
    }

    private boolean registered(List<Long> ids, List<String> keys) {
        // 直接批查当前行，不能用可能已经失效的设备缓存判断归属。
        try {
            for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
                List<Long> batch = ids.subList(start, Math.min(start + BATCH_SIZE, ids.size()));
                for (DeviceDO device : devices.listByIds(batch)) {
                    keys.add(device.getDeviceId());
                }
            }
        } catch (RuntimeException failure) {
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, failure.getMessage());
        }
        return store.hasRegistration(keys);
    }

    record WriteAccess(boolean registered, Set<Long> existing) {}

    WriteAccess lockWrites(List<DeviceDTO> changes) {
        return lock(ids(changes), keys(changes));
    }

    WriteAccess lockDeletes(List<Long> ids) {
        return lock(ids, List.of());
    }

    private WriteAccess lock(List<Long> ids, List<String> keys) {
        List<Long> ordered = ids.stream().filter(Objects::nonNull).distinct().sorted().toList();
        var locked = store.lockForWrite(ordered, keys);
        if (locked.registered()) {
            return new WriteAccess(true, Set.of());
        }
        Map<Long, String> extensions = new HashMap<>();
        locked.rows().forEach(row -> extensions.put(row.id(), row.extend()));
        // 原入口读取详情时会拒绝损坏的扩展串。先判完整批次的归属，再按请求顺序保留这项校验。
        try {
            for (Long id : ids) {
                if (extensions.get(id) != null) {
                    DeviceDTO.parseExtendInfo(extensions.get(id));
                }
            }
        } catch (RuntimeException failure) {
            throw new ServiceException(ServiceExceptionEnum.DEVICE_OPERATION_FAILED, failure.getMessage());
        }
        return new WriteAccess(false, Set.copyOf(extensions.keySet()));
    }
}
