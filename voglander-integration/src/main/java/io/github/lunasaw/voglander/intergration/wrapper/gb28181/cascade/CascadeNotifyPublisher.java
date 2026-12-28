package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.gb28181.common.entity.enums.CmdTypeEnum;
import io.github.lunasaw.gb28181.common.entity.notify.DeviceAlarmNotify;
import io.github.lunasaw.gb28181.common.entity.notify.DeviceOtherUpdateNotify;
import io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify;
import io.github.lunasaw.gb28181.common.entity.response.DeviceItem;
import io.github.lunasaw.gb28181.common.entity.response.DeviceResponse;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.gbproxy.client.transmit.request.subscribe.SubscriptionDialogs;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType;
import io.github.lunasaw.voglander.common.event.LocalMobilePositionEvent;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeSubscribeDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.CascadeSubscribeManager;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import io.github.lunasaw.gb28181.common.entity.notify.PTZPositionNotify;
import io.github.lunasaw.gb28181.common.entity.query.PTZPositionQuery;
import org.springframework.scheduling.annotation.Async;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 级联主动推送发布器（C3/C4/C5，出站推送单点收口）。
 *
 * <p>本地数据变更（通道上下线 / 告警 / 移动位置）时，遍历订阅了对应信息类型的上级，
 * 逐个主动 NOTIFY 推送。推送给上级的实体 deviceId 必须重映射为上级认识的
 * {@code cascade_channel_id}（不是本地 {@code local_channel_id}），重映射逻辑单点收口于本类。
 *
 * <p>只向 SDK 仍持有的对应上级和事件的有效订阅对话发送，不根据历史订阅记录重新建立会话。
 *
 * @author luna
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "sip.client.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CascadeNotifyPublisher {

    @Autowired(required = false)
    private CascadeQueryDetails details;

    boolean queryDetailsEnabled() {
        return details != null;
    }

    private record PositionTarget(String platform, String channel, String serial) {}
    private final ConcurrentHashMap<PositionTarget, Long> positionDue = new ConcurrentHashMap<>();
    private final AtomicLong nextCleanup = new AtomicLong();
    private record InitialPose(String platform, String alias) {}
    private final ConcurrentHashMap<InitialPose, String> waitingForDevice = new ConcurrentHashMap<>();

    private final CascadeSubscribeManager cascadeSubscribeManager;
    private final CascadePlatformManager  cascadePlatformManager;
    private final CascadeChannelManager   cascadeChannelManager;
    private final CascadeDeviceSupplier   cascadeDeviceSupplier;

    /** 目录初始通知发送当前完整共享快照。其他订阅先确认状态，随后只发送已授权的真实事件。 */
    void initial(String platformId, SubType type, String sn) {
        Endpoint ep = endpoint(platformId);
        if (ep == null) return;
        if (type == SubType.CATALOG) {
            var catalog = new DeviceResponse("Catalog", sn, ep.from.getUserId());
            var items = new java.util.ArrayList<DeviceItem>();
            for (var channel : cascadeChannelManager.listByPlatformId(platformId)) {
                if (!Integer.valueOf(1).equals(channel.getEnabled())) continue;
                String status = details == null ? "ON" : details.status(platformId, channel);
                if (status == null) continue;
                var item = new DeviceItem();
                item.setDeviceId(channel.getCascadeChannelId());
                item.setName(channel.getCascadeName() == null ? channel.getCascadeChannelId() : channel.getCascadeName());
                item.setManufacturer("Voglander");
                item.setModel("CascadeChannel");
                item.setOwner("Voglander");
                if (channel.getCascadeChannelId() != null && channel.getCascadeChannelId().length() >= 6) {
                    item.setCivilCode(channel.getCascadeChannelId().substring(0, 6));
                }
                item.setAddress(channel.getLocalDeviceId());
                item.setParentId(ep.from.getUserId());
                item.setStatus(status);
                items.add(item);
            }
            catalog.setSumNum(items.size());
            catalog.setDeviceItemList(items);
            ClientCommandSender.sendSubscribedCatalogSnapshot(ep.from, ep.to, sn, catalog);
        } else {
            String command = switch (type) {
                case ALARM -> "Alarm";
                case MOBILE_POSITION -> "MobilePosition";
                case PTZ_POSITION -> "PTZPosition";
                default -> throw new IllegalArgumentException("Unsupported subscription");
            };
            SubscriptionDialogs.notify(ep.from, ep.to, command, sn, null);
        }
    }

    /**
     * 目录变更 → 推送所有订阅了 Catalog 的上级。
     *
     * @param event ON/OFF/ADD/DEL/UPDATE
     */
    public void pushCatalogChange(String localDeviceId, String localChannelId, String event) {
        if ("ON".equals(event) && !waitingForDevice.isEmpty()) {
            for (var key : waitingForDevice.keySet()) {
                var channel = enabledChannel(key.platform(), localDeviceId, localChannelId);
                if (channel != null && key.alias().equals(channel.getCascadeChannelId())
                    && waitingForDevice.remove(key) != null) {
                    pushPtz(key.platform(), key.alias());
                }
            }
        }
        for (CascadeSubscribeDTO sub : cascadeSubscribeManager.listActiveByType(SubType.CATALOG)) {
            CascadeChannelDTO ch = enabledChannel(sub.getPlatformId(), localDeviceId, localChannelId);
            if (ch == null) {
                continue; // 该上级未暴露此通道
            }
            Endpoint ep = endpoint(sub.getPlatformId());
            if (ep == null) {
                continue;
            }
            DeviceOtherUpdateNotify.OtherItem item = new DeviceOtherUpdateNotify.OtherItem();
            item.setDeviceId(ch.getCascadeChannelId()); // 重映射为上级编码
            item.setEvent(event);
            if (ClientCommandSender.sendSubscribedCatalog(ep.from, ep.to, sub.getSn(), List.of(item)) == null) continue;
            log.info("推送目录变更: platformId={}, cascadeChannelId={}, event={}",
                sub.getPlatformId(), ch.getCascadeChannelId(), event);
        }
    }

    /** 告警 → 推送所有订阅了 Alarm 的上级。 */
    public void pushAlarm(String localDeviceId, String localChannelId, String alarmType,
        String alarmPriority, String alarmTime) {
        pushAlarm(localDeviceId, localChannelId, alarmType, alarmPriority, alarmTime, null);
    }

    public void pushAlarm(String localDeviceId, String localChannelId, String alarmType,
        String alarmPriority, String alarmTime, String alarmMethod) {
        for (CascadeSubscribeDTO sub : cascadeSubscribeManager.listActiveByType(SubType.ALARM)) {
            CascadeChannelDTO ch = enabledChannel(sub.getPlatformId(), localDeviceId, localChannelId);
            // 只有已共享设备的设备级告警才可用平台本端 ID 兜底。
            if (localChannelId == null && (localDeviceId == null || cascadeChannelManager.listByPlatformId(sub.getPlatformId())
                .stream().noneMatch(c -> localDeviceId.equals(c.getLocalDeviceId()) && Integer.valueOf(1).equals(c.getEnabled())))) {
                continue;
            }
            String cascadeDeviceId = ch != null ? ch.getCascadeChannelId() : null;
            if (cascadeDeviceId == null && localChannelId != null) {
                continue; // 指明了通道但该上级未暴露 → 跳过
            }
            if (details != null && localChannelId != null
                && !details.ownsAlarm(sub.getPlatformId(), localDeviceId, localChannelId, cascadeDeviceId)) continue;
            Endpoint ep = endpoint(sub.getPlatformId());
            if (ep == null) {
                continue;
            }
            String targetDeviceId = cascadeDeviceId != null ? cascadeDeviceId : ep.from.getUserId();
            DeviceAlarmNotify notify = new DeviceAlarmNotify();
            notify.setCmdType(CmdTypeEnum.ALARM.getType());
            notify.setSn(sub.getSn());
            notify.setDeviceId(targetDeviceId); // 重映射为上级编码
            notify.setAlarmPriority(alarmPriority);
            notify.setAlarmTime(alarmTime);
            notify.setAlarmMethod(alarmMethod);
            if (details != null && alarmType != null && alarmType.matches("[0-9]+")) {
                notify.setInfo(new DeviceAlarmNotify.AlarmInfo(alarmType));
            }
            if (ClientCommandSender.sendSubscribedAlarm(ep.from, ep.to, notify) == null) continue;
            log.info("推送告警: platformId={}, deviceId={}, type={}", sub.getPlatformId(), targetDeviceId, alarmType);
        }
    }

    /** 移动位置 → 推送所有订阅了 MobilePosition 的上级。 */
    public void pushMobilePosition(LocalMobilePositionEvent e) {
        for (CascadeSubscribeDTO sub : cascadeSubscribeManager.listActiveByType(SubType.MOBILE_POSITION)) {
            CascadeChannelDTO ch = e.getChannelId() == null ? soleIpcChannel(sub.getPlatformId(), e.getDeviceId())
                : enabledChannel(sub.getPlatformId(), e.getDeviceId(), e.getChannelId());
            if (ch == null) {
                continue;
            }
            Endpoint ep = endpoint(sub.getPlatformId());
            if (ep == null) {
                continue;
            }
            MobilePositionNotify notify = new MobilePositionNotify();
            notify.setDeviceId(ch.getCascadeChannelId());
            notify.setCmdType(CmdTypeEnum.MOBILE_POSITION.getType());
            notify.setSn(sub.getSn());
            notify.setTime(e.getTime());
            notify.setLongitude(parseDouble(e.getLongitude()));
            notify.setLatitude(parseDouble(e.getLatitude()));
            notify.setSpeed(parseDouble(e.getSpeed()));
            notify.setDirection(parseDouble(e.getDirection()));
            notify.setAltitude(parseDouble(e.getAltitude()));
            if (notify.getLongitude() == null || notify.getLatitude() == null || notify.getTime() == null) continue;
            if (!sendPosition(sub, ep, notify)) continue;
            log.info("推送移动位置: platformId={}, deviceId={}", sub.getPlatformId(), notify.getDeviceId());
        }
    }

    /** 设备级 GPS 只映射到唯一已共享的同设备 IPC 通道，绝不猜测多通道的归属。 */
    private boolean sendPosition(CascadeSubscribeDTO sub, Endpoint ep, MobilePositionNotify notify) {
        Integer interval = sub.getIntervalSec();
        if (interval == null || interval <= 0) {
            return ClientCommandSender.sendSubscribedPosition(ep.from, ep.to, notify) != null;
        }
        long now = System.nanoTime();
        long next = nextCleanup.get();
        if ((next == 0 || now - next >= 0) && nextCleanup.compareAndSet(next, now + TimeUnit.MINUTES.toNanos(1))) {
            positionDue.entrySet().removeIf(e -> now - e.getValue() >= 0);
        }
        var target = new PositionTarget(sub.getPlatformId(), notify.getDeviceId(), sub.getSn());
        long due = now + TimeUnit.SECONDS.toNanos(interval);
        Long previous = positionDue.putIfAbsent(target, due);
        if (previous != null && (now - previous < 0 || !positionDue.replace(target, previous, due))) return false;
        if (ClientCommandSender.sendSubscribedPosition(ep.from, ep.to, notify) != null) return true;
        positionDue.remove(target, due);
        return false;
    }

    /** 仅回报真实下级位置。上级订阅建立或一次云台操作结束后异步读取，不阻塞停止命令。 */
    @Async("sipNotifierExecutor")
    public void pushPtz(String platformId, String alias) {
        if (details == null) return;
        var platform = details.upper(platformId);
        if (platform == null) return;
        for (var sub : cascadeSubscribeManager.listActiveByPlatform(platformId)) {
            if (!SubType.PTZ_POSITION.name().equals(sub.getSubType())) continue;
            for (var channel : cascadeChannelManager.listByPlatformId(platformId)) {
                var id = channel.getCascadeChannelId();
                if (id == null || (alias != null && !alias.equals(id)) || !Integer.valueOf(1).equals(channel.getEnabled())) continue;
                var key = new InitialPose(platformId, id);
                if (channel.getLocalDeviceId() == null) continue;
                if (!details.connected(channel.getLocalDeviceId())) {
                    waitingForDevice.put(key, sub.getSn());
                    if (!details.connected(channel.getLocalDeviceId())) continue;
                }
                waitingForDevice.remove(key);
                var query = new PTZPositionQuery("PTZPosition", sub.getSn(), id);
                var pose = details.ptz(platform, query);
                if (pose == null) continue;
                var ep = endpoint(platformId);
                if (ep == null) return;
                SubscriptionDialogs.notify(ep.from, ep.to, "PTZPosition", sub.getSn(), new PTZPositionNotify(pose));
            }
        }
    }

    private CascadeChannelDTO soleIpcChannel(String platform, String device) {
        if (device == null) return null;
        var matches = cascadeChannelManager.listByPlatformId(platform).stream()
            .filter(c -> device.equals(c.getLocalDeviceId()) && Integer.valueOf(1).equals(c.getEnabled())).limit(2).toList();
        if (matches.size() != 1 || cascadeChannelManager.forwardingTarget(matches.get(0))
            != io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum.GB28181_IPC) return null;
        return matches.get(0);
    }

    private CascadeChannelDTO enabledChannel(String platformId, String localDeviceId, String localChannelId) {
        if (localDeviceId == null || localChannelId == null) return null;
        CascadeChannelDTO channel = cascadeChannelManager.getByPlatformAndChannel(platformId, localChannelId);
        return channel != null && localDeviceId.equals(channel.getLocalDeviceId())
            && Integer.valueOf(1).equals(channel.getEnabled()) ? channel : null;
    }

    /** 目录与告警订阅可跨越停用期，发送时须复核平台当前状态。 */
    private Endpoint endpoint(String platformId) {
        CascadePlatformDTO platform = cascadePlatformManager.getByPlatformId(platformId);
        if (platform == null) {
            log.warn("级联推送找不到上级平台配置: platformId={}", platformId);
            return null;
        }
        if (!CascadePlatformManager.isActiveUpper(platform)) {
            return null;
        }
        FromDevice from = cascadeDeviceSupplier.buildFromDevice(platform);
        ToDevice   to   = cascadeDeviceSupplier.buildToDevice(platform);
        return new Endpoint(from, to);
    }

    private Double parseDouble(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final class Endpoint {
        final FromDevice from;
        final ToDevice   to;

        Endpoint(FromDevice from, ToDevice to) {
            this.from = from;
            this.to = to;
        }
    }
}
