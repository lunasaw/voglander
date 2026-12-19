package io.github.lunasaw.voglander.manager.manager;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.common.constant.protocol.ProtocolConstants;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceConfigService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.device.DeviceRegistrationStore;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.DeviceConfigDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

/** Latest sanitized GB callback per asset, target and event type. Never trust an editable device extension. */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.gb28181.event-results-enabled", havingValue = "true")
public class GbEventResultManager {
    private final DeviceManager devices;
    private final DeviceChannelService channels;
    private final DeviceService assets;
    private final DeviceRegistrationStore registrations;
    private final DeviceConfigService configs;
    private static final String PREFIX = "gb.event.v1:";

    public record Result(String type, String targetId, long timestampMs, Map<String, Object> result) {}
    private record Stored(String owner, Result event) {}

    private static boolean gb(DeviceDTO device) {
        if (device == null || device.getId() == null || device.getId() <= 0 || device.getDeviceId() == null) return false;
        var kind = DeviceAgreementEnum.getByType(device.getType());
        return kind == DeviceAgreementEnum.GB28181_IPC || kind == DeviceAgreementEnum.GB28181_NVR;
    }

    /** The gateway's session is the owner, the XML deviceId may identify a channel of that owner. */
    public void accept(DeviceEvent event) {
        if (!ProtocolConstants.GB28181.equals(event.protocol()) || event.timestampMs() <= 0
            || event.deviceId() == null || event.deviceId().isBlank() || event.payload() == null) return;
        var payload = event.payload();
        if (!(payload.get("deviceId") instanceof String id) || id.isBlank()) return;
        if (payload.containsKey("channelId")) {
            if (!(payload.get("channelId") instanceof String channel) || channel.isBlank()
                || (!id.equals(event.deviceId()) && !id.equals(channel))) return;
            id = channel;
        }
        try {
            var summary = GbEventPayload.project(event.groupName(), payload);
            var device = devices.getByDeviceId(event.deviceId());
            if (!gb(device) || !event.deviceId().equals(device.getDeviceId())) return;
            var result = new Result(event.groupName(), id, event.timestampMs(), summary);
            Target target = targets(device, List.of(result)).get(id);
            if (target != null && target.covers(result)) save(device, target.key(), result);
        } catch (RuntimeException failure) {
            log.warn("GB28181 event result unavailable, type={}, cause={}", event.groupName(), failure.getClass().getSimpleName());
        }
    }

    private record Target(String key, long since) {
        boolean covers(Result result) {
            return result.timestampMs() > 0 && result.timestampMs() >= since;
        }
    }

    // Resolve all targets from current rows, not the device cache or client-editable extensions.
    private Map<String, Target> targets(DeviceDTO device, List<Result> results) {
        String owner = device.getDeviceId();
        if (results.isEmpty() || registrations.hasRegistration(List.of(owner))) return Map.of();
        long born = device.getCreateTime() == null ? 0 : device.createTimeToEpochMilli();
        Map<String, Target> allowed = new HashMap<>();
        allowed.put(owner, new Target("0", born));
        var ids = results.stream().map(Result::targetId).filter(id -> !owner.equals(id)).distinct().toList();
        for (int start = 0; start < ids.size(); start += 400) {
            var batch = ids.subList(start, Math.min(start + 400, ids.size()));
            Set<String> candidates = new HashSet<>(batch);
            if (registrations.hasRegistration(batch)) {
                candidates.removeIf(id -> registrations.hasRegistration(List.of(id)));
            }
            assets.list(Wrappers.<DeviceDO>lambdaQuery().select(DeviceDO::getDeviceId).in(DeviceDO::getDeviceId, batch))
                .forEach(asset -> candidates.remove(asset.getDeviceId()));
            if (candidates.isEmpty()) continue;
            var rows = channels.list(Wrappers.<DeviceChannelDO>lambdaQuery()
                .select(DeviceChannelDO::getId, DeviceChannelDO::getDeviceId, DeviceChannelDO::getChannelId,
                    DeviceChannelDO::getCreateTime)
                .eq(DeviceChannelDO::getDeviceId, owner).in(DeviceChannelDO::getChannelId, candidates));
            for (var row : rows) {
                String channel = row.getChannelId();
                if (!owner.equals(row.getDeviceId()) || !candidates.contains(channel)
                    || row.getId() == null || row.getId() <= 0) continue;
                long created = row.getCreateTime() == null ? 0
                    : row.getCreateTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
                allowed.put(channel, new Target(row.getId().toString(), Math.max(created, born)));
            }
        }
        return allowed;
    }

    private static String key(String target, Result result) {
        return PREFIX + target + ":" + result.type();
    }

    private static String watermark(long timestamp) {
        return String.format(Locale.ROOT, "%019d", timestamp);
    }

    private void save(DeviceDTO device, String target, Result latest) {
        var row = new DeviceConfigDO();
        row.setDeviceId(device.getId());
        row.setConfigKey(key(target, latest));
        row.setConfigValue(watermark(latest.timestampMs()));
        row.setExtend(JSON.toJSONString(new Stored(device.getDeviceId(), latest)));
        var previous = find(row);
        if (previous == null) {
            try {
                if (!configs.save(row)) throw new IllegalStateException("GB28181 result not inserted");
                return;
            } catch (DataAccessException race) {
                if (!(race instanceof DuplicateKeyException)
                    && !(race.getMostSpecificCause() instanceof SQLiteException sqlite
                        && sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE)) throw race;
                // Recover concurrent first insert only if the exact scoped key now exists.
                previous = find(row);
                if (previous == null) throw race;
            }
        }
        if (previous.getConfigValue().compareTo(row.getConfigValue()) >= 0) return;
        // Fixed-width positive millisecond strings preserve numeric order across all three dialects.
        boolean changed = configs.update(Wrappers.<DeviceConfigDO>lambdaUpdate()
            .eq(DeviceConfigDO::getId, previous.getId())
            .eq(DeviceConfigDO::getDeviceId, row.getDeviceId())
            .eq(DeviceConfigDO::getConfigKey, row.getConfigKey())
            .lt(DeviceConfigDO::getConfigValue, row.getConfigValue())
            .set(DeviceConfigDO::getConfigValue, row.getConfigValue())
            .set(DeviceConfigDO::getExtend, row.getExtend()));
        if (!changed) {
            var winner = find(row);
            if (winner == null || winner.getConfigValue().compareTo(row.getConfigValue()) < 0) {
                throw new IllegalStateException("GB28181 result not updated");
            }
        }
    }

    private DeviceConfigDO find(DeviceConfigDO row) {
        return configs.getOne(Wrappers.<DeviceConfigDO>lambdaQuery()
            .eq(DeviceConfigDO::getDeviceId, row.getDeviceId())
            .eq(DeviceConfigDO::getConfigKey, row.getConfigKey()));
    }

    public List<Result> latest(DeviceDTO device) {
        if (!gb(device)) return List.of();
        var results = new ArrayList<Result>();
        var rows = configs.list(Wrappers.<DeviceConfigDO>lambdaQuery()
            .select(DeviceConfigDO::getConfigKey, DeviceConfigDO::getConfigValue, DeviceConfigDO::getExtend)
            .eq(DeviceConfigDO::getDeviceId, device.getId()).likeRight(DeviceConfigDO::getConfigKey, PREFIX));
        var candidates = new HashMap<String, Result>();
        for (var row : rows) {
            var stored = JSON.parseObject(row.getExtend(), Stored.class);
            if (stored == null || !device.getDeviceId().equals(stored.owner())) continue;
            var event = stored.event();
            if (event != null && watermark(event.timestampMs()).equals(row.getConfigValue())) {
                candidates.put(row.getConfigKey(), event);
            }
        }
        var ownership = targets(device, List.copyOf(candidates.values()));
        for (var entry : candidates.entrySet()) {
            Result event = entry.getValue();
            Target target = ownership.get(event.targetId());
            if (target != null && target.covers(event) && entry.getKey().equals(key(target.key(), event))) results.add(event);
        }
        results.sort(Comparator.comparing(Result::type).thenComparing(Result::targetId));
        return results;
    }
}
