package io.github.lunasaw.voglander.service.recording;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Plan;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Source;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Window;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import java.time.Instant;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@lombok.AllArgsConstructor
@ConditionalOnProperty(name = {"voglander.recording-plans.enabled", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class RecordingPlans {
    public static class Missing extends RuntimeException {}
    public static class Denied extends RuntimeException {}
    public interface OnvifSource {
        String check(String device, String profile);
        Feed connect(String device, String profile);
    }
    public record Feed(String node, String url) {
        @Override public String toString() { return "ONVIF 录像来源"; }
    }

    private final RecordingPlanManager plans;
    private final UserManager users;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final OnvifSource onvif;
    private final Clock clock;

    @Autowired
    public RecordingPlans(RecordingPlanManager plans, UserManager users, DeviceManager devices, DeviceChannelManager channels,
                          OnvifSource onvif) {
        this(plans, users, devices, channels, onvif, Clock.systemUTC());
    }

    Instant now() { return clock.instant(); }

    public Plan create(Source source, Window window) {
        authorize(source);
        validate(window);
        if (!("GB28181".equals(source.protocol()) || source.onvif())
            || !source.deviceId().matches("[A-Za-z0-9_-]{1,128}")
            || !source.channelId().matches("[^\\p{Cc}]{1,256}") || source.channelId().isBlank()
            || !source.channelId().equals(source.channelId().strip())
            || (!source.onvif() && !(source.deviceId().matches("[0-9]{20}") && source.channelId().matches("[0-9]{20}")))) {
            throw new IllegalArgumentException();
        }
        check(source);
        try {
            return plans.create(source, window);
        } catch (org.springframework.dao.DataAccessException failure) {
            // SQLite constraint failures can be uncategorized. Confirm the exact source after rollback.
            if (plans.assigned(source)) throw new RecordingPlanManager.Conflict();
            throw failure;
        }
    }

    public Plan update(long id, long revision, Window window) {
        Plan original = detail(id);
        if (revision != original.revision()) throw new RecordingPlanManager.Conflict();
        if (window == null) {
            var current = original.window();
            window = new Window(current.zoneId(), current.days(), current.start(), current.end(), false);
        }
        validate(window);
        if (window.enabled()) check(original.source());
        return plans.revise(id, revision, window);
    }

    public List<Plan> list(long after, int limit) {
        authorize(null);
        if (after < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException();
        boolean permitted = canOperateOnvif();
        return plans.page(after, limit, permitted);
    }

    public Plan detail(long id) {
        authorize(null);
        if (id <= 0) throw new IllegalArgumentException();
        Plan plan = plans.get(id);
        if (plan == null) throw new Missing();
        authorize(plan.source());
        return plan;
    }

    public void authorize(Source source) {
        if (!users.hasEnabledUserGrant(1L, "Device:Cmd:Live")
            || (source != null && source.onvif() && !canOperateOnvif())) throw new Denied();
    }

    private boolean canOperateOnvif() {
        return users.hasEnabledUserGrant(1L, "Media:Onvif:List") && users.hasEnabledUserGrant(1L, "Media:Onvif:Operate");
    }

    String check(Source source) {
        if (source.onvif()) return onvif.check(source.deviceId(), source.channelId());
        var device = devices.getDtoByDeviceId(source.deviceId());
        var channel = channels.getDtoByDeviceId(source.deviceId(), source.channelId());
        var type = device == null ? null : DeviceAgreementEnum.getByType(device.getType());
        if ((type != DeviceAgreementEnum.GB28181_IPC && type != DeviceAgreementEnum.GB28181_NVR)
            || !source.deviceId().equals(device.getDeviceId()) || channel == null
            || !source.deviceId().equals(channel.getDeviceId()) || !source.channelId().equals(channel.getChannelId())) {
            throw new Missing();
        }
        return null;
    }

    private static void validate(Window window) {
        if (window.days().isEmpty() || window.days().size() > 7 || window.days().stream().distinct().count() != window.days().size()
            || window.days().stream().anyMatch(day -> day < 1 || day > 7)
            || window.zoneId().length() > 80 || !ZoneId.getAvailableZoneIds().contains(window.zoneId())
            || !window.start().matches("([01][0-9]|2[0-3]):[0-5][0-9]")
            || !window.end().matches("([01][0-9]|2[0-3]):[0-5][0-9]")
            || window.start().equals(window.end())) throw new IllegalArgumentException();
    }

    /** Compare the local clock at each real instant. A cross-midnight interval belongs to its starting day. */
    static boolean active(Window window, Instant now) {
        if (!window.enabled()) return false;
        var local = now.atZone(ZoneId.of(window.zoneId()));
        var time = local.toLocalTime();
        var day = local.getDayOfWeek();
        var start = LocalTime.parse(window.start());
        var end = LocalTime.parse(window.end());
        if (end.isAfter(start)) return window.days().contains(day.getValue()) && !time.isBefore(start) && time.isBefore(end);
        return window.days().contains(day.getValue()) && !time.isBefore(start)
            || window.days().contains(day.minus(1).getValue()) && time.isBefore(end);
    }
}
