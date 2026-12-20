package io.github.lunasaw.voglander.web.api.onvif;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.onvif.client.EventClient.Notification;
import io.github.lunasaw.voglander.manager.manager.OnvifAlarmManager;
import io.github.lunasaw.voglander.manager.manager.OnvifAlarmManager.Signal;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager.Registration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.onvif.unified-alarms-enabled", havingValue = "true", matchIfMissing = false)
class OnvifAlarmNotifications {
    private final OnvifAlarmManager alarms;

    private enum Kind {
        MOTION("IsMotion", 1, "ONVIF 移动侦测"),
        MOTION_ALARM("State", 1, "ONVIF 移动侦测"),
        INPUT("LogicalState", 2, "ONVIF 数字输入"),
        TAMPER("State", 2, "ONVIF 遮挡");

        final String field;
        final int type;
        final String description;

        Kind(String field, int type, String description) {
            this.field = field;
            this.type = type;
            this.description = description;
        }
    }

    /** 拉取已经成功。失败只保留脱敏后的待写数据，下次成功拉取（包括空批次）重试。 */
    List<Signal> accept(OnvifRegistry.Camera camera, List<Signal> pending, List<Notification> entries, int capacity) {
        var batch = new LinkedHashSet<>(pending);
        for (var entry : entries) {
            var signal = parse(entry);
            if (signal != null) batch.add(signal);
        }
        if (batch.isEmpty()) return List.of();
        var items = List.copyOf(batch);
        try {
            alarms.append(new Registration(camera.id(), camera.name(), camera.node(), camera.address()), items);
            return List.of();
        } catch (RuntimeException failure) {
            int dropped = Math.max(0, items.size() - capacity);
            log.warn("ONVIF 告警写入失败，保留至下次拉取 camera={}, error={}, dropped={}",
                camera.id(), failure.getClass().getSimpleName(), dropped);
            return List.copyOf(items.subList(dropped, items.size()));
        }
    }

    private static Signal parse(Notification entry) {
        if (entry.topic() == null || entry.utc() == null) return null;
        String topic = entry.topic().strip().replaceFirst("^[a-zA-Z_][a-zA-Z0-9_.-]*:", "");
        Kind kind = switch (topic) {
            case "Motion", "RuleEngine/CellMotionDetector/Motion" -> Kind.MOTION;
            case "VideoSource/MotionAlarm" -> Kind.MOTION_ALARM;
            case "Device/Trigger/DigitalInput" -> Kind.INPUT;
            case "VideoSource/Tamper" -> Kind.TAMPER;
            default -> null;
        };
        if (kind == null) return null;
        String state = entry.data().get(kind.field);
        if (!"true".equals(state) && !"1".equals(state)) return null;
        try {
            var instant = Instant.parse(entry.utc());
            int year = instant.atZone(ZoneOffset.UTC).getYear();
            if (year < 1000 || year > 9999) return null;
            var fields = new TreeMap<>(entry.data());
            fields.put(kind.field, "true");
            byte[] key = JSON.toJSONBytes(List.of(kind.name(), instant.toString(), fields));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key);
            String marker = JSON.toJSONString(Map.of("onvifEvent", HexFormat.of().formatHex(digest)));
            return new Signal(instant, kind.type, kind.description, marker);
        } catch (DateTimeException invalid) {
            return null;
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
