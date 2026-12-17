package io.github.lunasaw.voglander.manager.manager;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.repository.bootstrap.StartupOfflineDeviceStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class StartupOfflineDeviceManager {
    private static final String INVENTORY = "bootstrap.startupDeviceExamples.v1";
    private static final String LOCATIONS = "bootstrap.startupDeviceExampleLocations.v1";
    private static final int GB_TYPE = DeviceAgreementEnum.GB28181_IPC.getType();
    private static final int ONVIF_TYPE = DeviceAgreementEnum.ONVIF_IPC.getType();

    private final StartupOfflineDeviceStore store;
    private final TransactionTemplate transaction;

    public StartupOfflineDeviceManager(StartupOfflineDeviceStore store, PlatformTransactionManager transactions) {
        this.store = store;
        this.transaction = new TransactionTemplate(transactions);
    }

    public record Example(String deviceId, String registryId, String address, String channelId, String name,
                          Instant registered, Instant seenAt, String metadata, String longitude, String latitude,
                          String positionMetadata) {}

    public void seed(List<Example> gb, List<Example> onvif, String ip, String server,
                     BiPredicate<String, String> hasExampleHistory) {
        seedOnce(INVENTORY, () -> {
            if (!store.hasGb(GB_TYPE, DeviceAgreementEnum.GB28181_NVR.getType())) {
                for (var row : gb) {
                    if (insertDevice(row, GB_TYPE, ip, server)) {
                        store.insertChannel(row.deviceId(), row.channelId(), "启动示例 · 主通道", row.seenAt());
                    }
                }
            }
            if (!store.hasOnvif(ONVIF_TYPE)) {
                for (var row : onvif) {
                    if (insertDevice(row, ONVIF_TYPE, ip, server)) {
                        requireOne(store.insertRegistration(row.registryId(), row.name(), server, row.address()));
                    }
                }
            }
            if (!store.hasPlatform()) {
                requireOne(store.insertPlatform(StartupExampleIdentity.UPSTREAM_PLATFORM_ID, ip,
                    JSON.toJSONString(Map.of("startupExample", true, "name", "启动示例 · 上级平台"))));
            }
        });
        seedOnce(LOCATIONS, () -> {
            for (var row : gb) addPosition(row, GB_TYPE, hasExampleHistory);
            for (var row : onvif) {
                if (store.registered(row.registryId(), row.address())) addPosition(row, ONVIF_TYPE, hasExampleHistory);
            }
        });
    }

    private boolean insertDevice(Example row, int type, String ip, String server) {
        return store.insertDevice(row.deviceId(), type, row.name(), ip, server,
            row.registered(), row.seenAt(), row.metadata()) == 1;
    }

    private void addPosition(Example row, int type, BiPredicate<String, String> hasExampleHistory) {
        String metadata = store.offlineMetadata(row.deviceId(), type);
        if (metadata == null || !hasExampleHistory.test(row.deviceId(), metadata)) return;
        store.insertPosition(row.deviceId(), row.channelId(), row.longitude(), row.latitude(),
            row.seenAt(), row.positionMetadata());
    }

    private void seedOnce(String marker, Runnable insert) {
        if (store.recorded(marker)) return;
        try {
            transaction.executeWithoutResult(status -> {
                // Write first: concurrent SQLite readers cannot both upgrade a shared snapshot to a writer.
                try {
                    requireOne(store.record(marker, System.currentTimeMillis()));
                } catch (DataAccessException failure) {
                    throw new MarkerFailure(failure);
                }
                insert.run();
            });
        } catch (MarkerFailure failure) {
            // Read the winner's committed marker only after rollback. Never swallow a data write failure.
            if (!store.recorded(marker)) throw failure.failure;
        }
    }

    private static void requireOne(int affected) {
        if (affected != 1) throw new IllegalStateException("Offline example insert failed");
    }

    private static final class MarkerFailure extends RuntimeException {
        private final DataAccessException failure;

        private MarkerFailure(DataAccessException failure) {
            super(failure);
            this.failure = failure;
        }
    }
}
