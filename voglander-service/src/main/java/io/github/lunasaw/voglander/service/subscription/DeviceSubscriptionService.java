package io.github.lunasaw.voglander.service.subscription;

import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.luna.common.dto.ResultDTO;

import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.constant.device.SubscriptionConstant;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.subscribe.VoglanderServerSubscribeCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceSubscriptionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import lombok.extern.slf4j.Slf4j;

/**
 * GB28181-2022 设备订阅编排服务（位置 / 目录 / 告警）。
 * <p>
 * 职责：开/关订阅（意图持久化 + 在线即刻下发 SUBSCRIBE / 离线 PENDING）、注册即重订阅（需求 4）、续订。
 * 意图与运行态分离：开关改意图，意图驱动 SUBSCRIBE 下发，callId 同步回填供 refresh/unsubscribe 复用 dialog。
 * </p>
 *
 * @author luna
 */
@Slf4j
@Service
public class DeviceSubscriptionService {

    @Autowired
    private DeviceSubscriptionManager       subscriptionManager;

    @Autowired
    private DeviceManager                   deviceManager;

    @Autowired
    private VoglanderServerSubscribeCommand subscribeCommand;

    /**
     * 订阅总开关：关闭则 toggle/重订阅/续订均仅持久化意图、不向设备下发 SUBSCRIBE（方案 §8）。
     */
    @Value("${gateway.gb28181.subscription.enabled:true}")
    private boolean                         subscriptionEnabled;

    @Value("${gateway.gb28181.subscription.default-expires:" + SubscriptionConstant.DEFAULT_EXPIRES + "}")
    private int                             defaultExpires;

    @Value("${gateway.gb28181.subscription.position-interval:" + SubscriptionConstant.DEFAULT_POSITION_INTERVAL + "}")
    private int                             positionInterval;

    /**
     * 开启订阅：持久化意图；总开关开启 + 设备在线则即刻下发 SUBSCRIBE，否则标 PENDING 等注册钩子补发。
     */
    public boolean enable(String deviceId, SubscriptionConstant.Type type) {
        subscriptionManager.upsertIntent(deviceId, type, true);
        if (!subscriptionEnabled) {
            subscriptionManager.markPending(deviceId, type);
            log.info("订阅总开关关闭，仅持久化意图不下发, deviceId={}, type={}", deviceId, type);
            return true;
        }
        DeviceDTO device = deviceManager.getDtoByDeviceId(deviceId);
        if (device == null || !Objects.equals(device.getStatus(), DeviceConstant.Status.ONLINE)) {
            subscriptionManager.markPending(deviceId, type);
            log.info("设备离线，订阅意图已持久化待注册补发, deviceId={}, type={}", deviceId, type);
            return true;
        }
        DeviceSubscriptionDTO previous = subscriptionManager.getByDeviceAndType(deviceId, type);
        return doSubscribe(deviceId, type, previous == null ? null : previous.getCallId());
    }

    /**
     * 关闭本地订阅意图；设备侧退订失败时返回 false，并保留会话 ID 供重试。
     * PENDING / FAILED 记录也可能仍有设备侧对话，不能只按 ACTIVE 判断。
     */
    public boolean disable(String deviceId, SubscriptionConstant.Type type) {
        subscriptionManager.upsertIntent(deviceId, type, false);
        DeviceSubscriptionDTO sub = subscriptionManager.getByDeviceAndType(deviceId, type);
        if (sub != null && sub.getCallId() != null) {
            try {
                ResultDTO<Void> result = subscribeCommand.unsubscribe(sub.getCallId());
                if (result == null || !result.isSuccess()) {
                    log.warn("设备侧撤销订阅未下发，保留本地关闭意图和对话, deviceId={}, type={}, msg={}",
                        deviceId, type, result != null ? result.getMessage() : "无响应");
                    subscriptionManager.markFailed(deviceId, type);
                    return false;
                }
            } catch (Exception e) {
                log.warn("设备侧撤销订阅下发异常，保留本地关闭意图和对话, deviceId={}, type={}, error={}",
                    deviceId, type, e.getMessage());
                subscriptionManager.markFailed(deviceId, type);
                return false;
            }
        }
        subscriptionManager.markInactive(deviceId, type);
        return true;
    }

    /**
     * 设备重启和在线重发 REGISTER 都会触发重订阅。后者的旧对话可能仍在推送。
     */
    public void resubscribeOnRegister(String deviceId) {
        if (!subscriptionEnabled) {
            return;
        }
        for (DeviceSubscriptionDTO sub : subscriptionManager.listEnabledByDevice(deviceId)) {
            try {
                doSubscribe(deviceId, SubscriptionConstant.Type.valueOf(sub.getSubType()), sub.getCallId());
            } catch (Exception e) {
                log.warn("注册重订阅单类失败, deviceId={}, type={}, 错误={}", deviceId, sub.getSubType(), e.getMessage());
            }
        }
    }

    /**
     * 续订：过期前 refresh，失败回退为完整 SUBSCRIBE。
     */
    public void refreshExpiring() {
        if (!subscriptionEnabled) {
            return;
        }
        java.time.LocalDateTime threshold = java.time.LocalDateTime.now().plusSeconds(SubscriptionConstant.REFRESH_AHEAD_SECONDS);
        for (DeviceSubscriptionDTO sub : subscriptionManager.listExpiring(threshold)) {
            SubscriptionConstant.Type type = SubscriptionConstant.Type.valueOf(sub.getSubType());
            ResultDTO<String> r = subscribeCommand.refresh(sub.getCallId(), defaultExpires);
            if (r != null && r.isSuccess()) {
                subscriptionManager.markActive(sub.getDeviceId(), type, sub.getCallId(), defaultExpires);
            } else {
                log.info("续订失败，回退重发完整 SUBSCRIBE, deviceId={}, type={}", sub.getDeviceId(), type);
                doSubscribe(sub.getDeviceId(), type, sub.getCallId());
            }
        }
    }

    /**
     * 下发一类订阅 SUBSCRIBE，成功回填 callId/expireTime（markActive），失败 markFailed。
     */
    private boolean doSubscribe(String deviceId, SubscriptionConstant.Type type, String previousCallId) {
        ResultDTO<String> r;
        switch (type) {
            case CATALOG:
                r = subscribeCommand.subscribeCatalog(deviceId, defaultExpires);
                break;
            case MOBILE_POSITION:
                r = subscribeCommand.subscribeMobilePosition(deviceId, positionInterval, defaultExpires);
                break;
            case ALARM:
                r = subscribeCommand.subscribeAlarm(deviceId, defaultExpires);
                break;
            default:
                return false;
        }
        if (r != null && r.isSuccess() && r.getData() != null && !r.getData().isBlank()) {
            subscriptionManager.markActive(deviceId, type, r.getData(), defaultExpires);
            if (previousCallId != null && !previousCallId.equals(r.getData())) {
                retireSuperseded(deviceId, type, previousCallId);
            }
            return true;
        }
        subscriptionManager.markFailed(deviceId, type);
        return false;
    }

    /** 只在新订阅成功下发并记录后清理旧对话。旧设备已离线或旧对话已过期不影响新订阅。 */
    private void retireSuperseded(String deviceId, SubscriptionConstant.Type type, String previousCallId) {
        try {
            if (!subscribeCommand.ownsSubscription(deviceId, previousCallId)) return;
            ResultDTO<Void> result = subscribeCommand.unsubscribe(previousCallId);
            if (result == null || !result.isSuccess()) {
                log.warn("旧订阅撤销未下发，等待到期, deviceId={}, type={}", deviceId, type);
            }
        } catch (RuntimeException e) {
            log.warn("旧订阅撤销异常，等待到期, deviceId={}, type={}, error={}", deviceId, type, e.getClass().getSimpleName());
        }
    }
}
