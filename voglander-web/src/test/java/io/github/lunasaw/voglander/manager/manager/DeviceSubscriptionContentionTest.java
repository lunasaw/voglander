package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.constant.device.SubscriptionConstant.Type;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceSubscriptionDTO;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;

class DeviceSubscriptionContentionTest extends BaseAsyncTest {

    @Autowired
    private DeviceSubscriptionManager subscriptions;
    @Autowired
    private TransactionTemplate transactions;

    @Test
    void enablingAlarmDuringPositionNotifyKeepsBothWrites() throws Exception {
        String device = UniqueKeyFactory.deviceId();
        try {
            subscriptions.upsertIntent(device, Type.MOBILE_POSITION, true);
            Long id = subscriptions.upsertIntent(device, Type.ALARM, false);
            CompletableFuture<Long> toggle = transactions.execute(status -> {
                subscriptions.touchLastNotify(device, Type.MOBILE_POSITION, LocalDateTime.now());
                var write = CompletableFuture.supplyAsync(() -> subscriptions.upsertIntent(device, Type.ALARM, true));
                try {
                    write.get(300, TimeUnit.MILLISECONDS);
                } catch (TimeoutException waitingOnWriter) {
                    // SQLite serializes writes. Commit this NOTIFY so the second transaction can finish.
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                } catch (java.util.concurrent.ExecutionException failed) {
                    throw new AssertionError(failed.getCause());
                }
                return write;
            });
            assertNotNull(toggle);
            assertEquals(id, toggle.get(5, TimeUnit.SECONDS));
            assertEquals(1, subscriptions.getByDeviceAndType(device, Type.ALARM).getEnabled());
            assertNotNull(subscriptions.getByDeviceAndType(device, Type.MOBILE_POSITION).getLastNotifyTime());
        } finally {
            var query = new DeviceSubscriptionDTO();
            query.setDeviceId(device);
            subscriptions.deleteOne(query);
        }
    }
}
