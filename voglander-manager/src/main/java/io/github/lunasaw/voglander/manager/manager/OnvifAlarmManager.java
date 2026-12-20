package io.github.lunasaw.voglander.manager.manager;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import io.github.lunasaw.voglander.manager.domaon.dto.AlarmDTO;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager.Registration;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 跨会话的幂等性由登记行锁与已提交的告警共同保证。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OnvifAlarmManager {
    private final OnvifDeviceStore store;
    private final OnvifDeviceManager cameras;
    private final AlarmManager alarms;
    private final ApplicationEventPublisher events;

    public record Signal(Instant time, int type, String description, String marker) {}

    @Transactional(rollbackFor = Exception.class)
    public void append(Registration expected, List<Signal> signals) {
        String deviceId = OnvifDeviceManager.assetDeviceId(expected.id());
        if (!owns(expected, deviceId)) return;
        for (Signal signal : signals) {
            if (alarms.hasOnvifEvent(deviceId, signal.marker())) continue;
            var alarm = new AlarmDTO();
            alarm.setDeviceId(deviceId);
            alarm.setChannelId(deviceId);
            alarm.setAlarmType(signal.type());
            alarm.setAlarmTime(LocalDateTime.ofInstant(signal.time(), ZoneId.systemDefault()));
            alarm.setDescription(signal.description());
            alarm.setExtend(signal.marker());
            alarms.add(alarm);
            // AlarmCreatedEvent 也会进入国标级联。只发与原告警同形的 SSE。
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        events.publishEvent(new SseRelayEvent("alarm.new", Map.of("deviceId", deviceId)));
                    } catch (RuntimeException failure) {
                        log.warn("ONVIF 告警已提交，SSE 投递失败 deviceId={}, error={}", deviceId, failure.getClass().getSimpleName());
                    }
                }
            });
        }
    }

    private boolean owns(Registration expected, String deviceId) {
        var source = store.lockAlarmSource(expected.id(), deviceId);
        if (source == null || !deviceId.equals(source.deviceId())
            || source.type() != DeviceAgreementEnum.ONVIF_IPC.getType()) return false;
        var row = source.registration();
        URI endpoint = URI.create(expected.address());
        int port = endpoint.getPort() >= 0 ? endpoint.getPort() : ("https".equals(endpoint.getScheme()) ? 443 : 80);
        return expected.id().equals(row.id()) && expected.address().equals(row.endpoint())
            && expected.node().equals(row.serverId()) && expected.node().equals(source.node())
            && endpoint.getHost().equals(source.host()) && port == source.port()
            && cameras.getCascadeRegistration(deviceId, deviceId) != null;
    }
}
