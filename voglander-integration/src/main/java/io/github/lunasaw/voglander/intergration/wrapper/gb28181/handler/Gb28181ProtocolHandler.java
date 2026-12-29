package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceKeepLiveNotify;
import io.github.lunasaw.gb28181.common.entity.notify.MediaStatusNotify;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigDownloadResponse;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigResponse;
import io.github.lunasaw.gb28181.common.entity.response.DeviceInfo;
import io.github.lunasaw.gb28181.common.entity.response.DeviceItem;
import io.github.lunasaw.gb28181.common.entity.response.DeviceRecord;
import io.github.lunasaw.gb28181.common.entity.response.DeviceResponse;
import io.github.lunasaw.gb28181.common.entity.response.DeviceStatus;
import io.github.lunasaw.gb28181.common.entity.response.PTZPositionResponse;
import io.github.lunasaw.gb28181.common.entity.response.PresetQueryResponse;
import io.github.lunasaw.voglander.client.domain.device.qo.DeviceInfoReq;
import io.github.lunasaw.voglander.client.domain.device.qo.DeviceRegisterReq;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.client.service.device.DeviceRegisterService;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.constant.device.SubscriptionConstant;
import io.github.lunasaw.voglander.common.constant.protocol.ProtocolConstants;
import io.github.lunasaw.voglander.common.enums.DeviceProtocolEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.event.ProtocolEventHandler;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.GbEventResultManager;
import io.github.lunasaw.voglander.manager.manager.DevicePositionManager;
import io.github.lunasaw.voglander.manager.manager.DeviceSubscriptionManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.client.domain.event.DeviceSignalIngestResult;
import io.github.lunasaw.voglander.client.service.event.DeviceSignalIngestPort;
import io.github.lunasaw.voglander.manager.event.DeviceEventDiagnostics;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.RecordInfoCacheManager;
import io.github.lunasaw.voglander.manager.domaon.dto.AlarmDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.routing.DeviceNodeRouteService;
import io.github.lunasaw.voglander.common.event.SseRelayEvent;
import org.springframework.context.ApplicationEventPublisher;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk.GbBroadcastInvites;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk.GbTalkService;
import lombok.extern.slf4j.Slf4j;

/**
 * GB28181 协议事件处理器（Phase 3 / PROTOCOL S2）。
 * <p>
 * 承接原 {@code VoglanderBusinessNotifier} 的整段 switch 逻辑，但只认归一化的
 * {@link DeviceEvent}（{@code group/name}），<strong>不 import 任何 sip-gateway 框架类型</strong>
 * （{@code GatewayEvent}/{@code BusinessNotifier} 等���，从而把协议处理与具体 gateway 产品解耦。
 * payload 仍走 FastJSON2 反序列化为 GB28181 实体（项目类型转换规范）。
 * </p>
 *
 * @author luna
 * @since Phase 3
 */
@Slf4j
@Component
public class Gb28181ProtocolHandler implements ProtocolEventHandler {

    @Autowired
    private DeviceRegisterService deviceRegisterService;

    @Autowired
    private DeviceManager         deviceManager;

    @Autowired(required = false)
    private GbEventResultManager eventResults;

    @Autowired
    private DeviceChannelManager  deviceChannelManager;

    @Autowired
    private MediaSessionManager   mediaSessionManager;

    @Autowired(required = false)
    private DeviceNodeRouteService  deviceNodeRouteService;

    @Autowired
    private AlarmManager            alarmManager;

    @Autowired
    private RecordInfoCacheManager  recordInfoCacheManager;

    @Autowired
    private DeviceSubscriptionManager subscriptionManager;

    @Autowired
    private DevicePositionManager     devicePositionManager;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired(required = false)
    private GbTalkService talk;

    @Autowired(required = false)
    private GbBroadcastInvites broadcastInvites;

    @Autowired(required = false)
    private Gb28181MotionSignalNormalizer motionSignalNormalizer;

    @Autowired(required = false)
    private DeviceSignalIngestPort deviceSignalIngestPort;

    @Autowired(required = false)
    private GbRegistrationBindings registrationBindings;

    @Value("${voglander.event.gb28181.ingestion-enabled:true}")
    private volatile boolean motionIngestionEnabled = true;

    public enum MotionDelivery {
        DISABLED, NOT_NORMALIZED, ACCEPTED, DUPLICATE, REJECTED, RETRYABLE_FAILURE, UNEXPECTED_FAILURE
    }

    private final ConcurrentHashMap<MotionDelivery, LongAdder> motionCounts = new ConcurrentHashMap<>();

    public long motionCount(MotionDelivery delivery) {
        var count = motionCounts.get(delivery);
        return count == null ? 0 : count.sum();
    }

    private void countMotion(MotionDelivery delivery) {
        motionCounts.computeIfAbsent(delivery, ignored -> new LongAdder()).increment();
    }

    /** 心跳 SSE 节流：deviceId → 上次推送的毫秒时间戳（≥5s 才推） */
    private final ConcurrentHashMap<String, Long> keepaliveLastSseMs = new ConcurrentHashMap<>();
    private static final long KEEPALIVE_SSE_THROTTLE_MS = 5_000L;

    @Override
    public String protocol() {
        return ProtocolConstants.GB28181;
    }

    @Override
    public void handle(DeviceEvent event) {
        String groupName = event.groupName();
        switch (groupName) {
            // ========== Lifecycle ==========
            case "Lifecycle.Register":
                handleRegister(event);
                break;
            case "Lifecycle.Online":
                // 🔴 C3（1.0.4）：携带时间戳，使 patchLiveness 内部单调条件 + R4 终态保护生效
                deviceManager.patchLiveness(event.deviceId(), DeviceConstant.Status.ONLINE, LocalDateTime.now());
                // B5(b)：上线显式续期路由 TTL
                if (deviceNodeRouteService != null) {
                    deviceNodeRouteService.renewDevice(event.deviceId());
                }
                log.info("设备上线, deviceId={}", event.deviceId());
                publishVisual("device.online", event.deviceId(), null, null);
                break;
            case "Lifecycle.Offline":
                handleOffline(event);
                break;
            case "Lifecycle.RemoteAddressChanged":
                handleRemoteAddressChanged(event);
                break;
            case "Lifecycle.RegisterChallenge":
                log.debug("设备注册挑战, deviceId={}", event.deviceId());
                break;

            // ========== Notify ==========
            case "Notify.Keepalive":
                handleKeepalive(event);
                break;
            case "Notify.Alarm":
                handleAlarm(event);
                break;
            case "Notify.MobilePosition":
                handleMobilePosition(event, true);
                break;
            case "Notify.MediaStatus":
                handleMediaStatus(event);
                break;
            case "Notify.UpgradeResult":
            case "Notify.SnapShotFinished":
            case "Notify.VideoUpload":
                if (eventResults != null) {
                    eventResults.accept(event);
                    break;
                }
                log.info("设备通知事件, type={}, deviceId={}", event.type(), event.deviceId());
                break;

            // ========== Response ==========
            case "Response.Catalog":
                handleCatalog(event);
                break;
            case "Response.DeviceInfo":
                handleDeviceInfo(event);
                break;
            case "Response.DeviceStatus":
                handleDeviceStatus(event);
                break;
            case "Response.PtzPosition":
                handlePtzPosition(event);
                break;
            case "Response.PresetQuery":
                handlePreset(event);
                break;
            case "Response.Config":
                handleConfig(event);
                break;
            case "Response.ConfigDownload":
                handleConfigDownload(event);
                break;
            case "Response.MobilePosition":
                handleMobilePosition(event, false);
                break;
            case "Response.Alarm":
                publishReceipt("device.alarm_query", event);
                break;
            case "Response.DeviceControl":
                publishReceipt("device.control", event);
                break;
            case "Response.Broadcast":
                publishReceipt("device.broadcast", event);
                break;
            case "Response.RecordInfo":
                handleRecordInfo(event);
                break;
            case "Response.NotifyUpdate":
                handleCatalogNotifyUpdate(event);
                break;
            case "Response.SdCardStatus":
            case "Response.HomePosition":
            case "Response.CruiseTrackList":
            case "Response.CruiseTrack":
                if (eventResults != null) {
                    eventResults.accept(event);
                    break;
                }
                // Fall through to the existing log-only path when disabled.
            case "Response.Subscribe":
            case "Response.DeviceInfoError":
            case "Response.DeviceInfoRequest":
                log.info("设备响应事件, type={}, deviceId={}, sn={}", event.type(), event.deviceId(), event.correlationId());
                break;

            // ========== Session ==========
            case "Session.InviteOk":
                // 标准通道寻址下 event.deviceId() 被 To 头回显污染为 channelId，不可信；
                // 改以 callId 关联会话（startLive 已回填真实 callId 到占位行），从会话表取权威 deviceId/channelId。
                String okCallId = event.correlationId();
                if (talk != null && talk.inviteOk(okCallId, event.deviceId(),
                    event.payload() != null && event.payload().get("talkAnswerSdp") instanceof String sdp ? sdp : null)) break;
                mediaSessionManager.onInviteOk(okCallId);
                MediaSessionDTO okSession = mediaSessionManager.getByCallId(okCallId);
                if (okSession != null && okSession.getDeviceId() != null && okSession.getChannelId() != null) {
                    boolean promoted = deviceChannelManager.promoteOnlineIfOffline(
                        okSession.getDeviceId(), okSession.getChannelId(), LocalDateTime.now());
                    if (promoted) {
                        log.info("会话建立提升通道在线 - deviceId={}, channelId={}",
                            okSession.getDeviceId(), okSession.getChannelId());
                    }
                }
                log.info("会话建立, callId={}, deviceId={}, channelId={}", okCallId,
                    okSession != null ? okSession.getDeviceId() : null,
                    okSession != null ? okSession.getChannelId() : null);
                publishVisual("session.invite_ok",
                    okSession != null ? okSession.getDeviceId() : null, "callId", okCallId);
                break;
            case "Session.InviteFailure":
                if (talk != null && talk.ended(event.correlationId(), event.deviceId())) break;
                if (!mediaSessionManager.confirmEstablishmentDialogEnded(event.correlationId())) {
                    mediaSessionManager.onInviteFailure(event.correlationId(), intFromPayload(event, "statusCode"));
                }
                break;
            case "Session.Ack":
                mediaSessionManager.onAck(event.correlationId());
                break;
            case "Session.Bye":
                if (talk != null && talk.ended(event.correlationId(), event.deviceId())) break;
                if (!mediaSessionManager.confirmEstablishmentDialogEnded(event.correlationId()) && event.deviceId() != null) {
                    mediaSessionManager.onBye(event.deviceId());
                }
                log.info("会话结束(BYE), deviceId={}", event.deviceId());
                publishVisual("session.bye", event.deviceId(), "callId", event.correlationId());
                break;
            case "Session.InviteTrying":
                log.debug("会话尝试中, callId={}, deviceId={}", event.correlationId(), event.deviceId());
                break;
            case "Session.ByeError":
                log.warn("会话结束异常, deviceId={}, payload={}", event.deviceId(), event.payload());
                break;
            case "Session.ServerInvite":
                if (broadcastInvites != null && event.payload() != null
                    && event.payload().get("ctxKey") instanceof String contextKey
                    && broadcastInvites.answer(event.correlationId(), contextKey)) break;
                log.info("收到设备 INVITE, callId={}", event.correlationId());
                break;

            default:
                log.debug("未处理的 gb28181 事件: {}, deviceId={}", event.type(), event.deviceId());
                break;
        }
    }

    // ================================
    // Lifecycle 处理
    // ================================

    /**
     * 设备注册：payload 为 RegisterInfo（registerTime/expire/transport/localIp/remoteIp/remotePort）。
     */
    private void handleRegister(DeviceEvent event) {
        String deviceId = event.deviceId();
        Map<String, Object> payload = event.payload();

        DeviceRegisterReq req;
        if (event.ingress() instanceof GbRegistrationBindings.Registration registration) {
            var session = registration.session();
            if (session == null || deviceId == null || !deviceId.equals(session.senderId()) || !session.isCurrent()) {
                return;
            }
            req = new DeviceRegisterReq(session::isCurrent);
        } else {
            req = new DeviceRegisterReq();
        }
        req.setDeviceId(deviceId);
        // GB28181 REGISTER 只确认协议，不能据此把已登记的 NVR 改成 IPC。
        req.setProtocol(DeviceProtocolEnum.GB28181.getType());
        if (payload != null) {
            // sip-gateway versions use both singular and header-style names
            // for the REGISTER lease. Preserve an explicit zero in either form.
            Object expire = payload.containsKey("expire") ? payload.get("expire") : payload.get("expires");
            req.setExpire(intValue(expire));
            req.setTransport(stringValue(payload.get("transport")));
            req.setLocalIp(stringValue(payload.get("localIp")));
            req.setRemoteIp(stringValue(payload.get("remoteIp")));
            req.setRemotePort(intValue(payload.get("remotePort")));
            req.setRegisterTime(epochToLocalDateTime(payload.get("registerTime")));
            log.debug("handleRegister - deviceId={}, payload.transport={}, req.transport={}",
                deviceId, payload.get("transport"), req.getTransport());
        }
        if (req.getRegisterTime() == null) {
            req.setRegisterTime(LocalDateTime.now());
        }
        // REGISTER with Expires: 0 is an explicit device unregister. Some
        // gateway versions expose it as Lifecycle.Register, so handle the
        // lease release here instead of writing the device ONLINE again.
        if (req.getExpire() != null && req.getExpire() <= 0) {
            handleOffline(event);
            return;
        }
        var registration = deviceRegisterService.login(req);
        if (!req.sessionCurrent()) {
            return;
        }
        if (registration != null && registration.isSuccess() && registrationBindings != null) {
            registrationBindings.registered(event);
        }
        log.info("设备注册, deviceId={}, transport={}, remoteIp={}, remotePort={}",
            deviceId, req.getTransport(), req.getRemoteIp(), req.getRemotePort());
        /* SSE device.register */
        Map<String, Object> sseData = new HashMap<>();
        sseData.put("deviceId", deviceId);
        sseData.put("remoteIp", req.getRemoteIp() != null ? req.getRemoteIp() : "");
        sseData.put("remotePort", req.getRemotePort() != null ? req.getRemotePort() : 0);
        sseData.put("transport", req.getTransport() != null ? req.getTransport() : "");
        sseData.put("expire", req.getExpire() != null ? req.getExpire() : 0);
        sseData.put("ts", System.currentTimeMillis());
        eventPublisher.publishEvent(new SseRelayEvent("device.register", sseData));
    }

    private void handleOffline(DeviceEvent event) {
        if (registrationBindings != null) {
            registrationBindings.disconnected(event);
        }
        if (talk != null) talk.deviceOffline(event.deviceId());
        deviceRegisterService.offline(event.deviceId());
        // 🔴 Stage 2（1.0.4）：级联通道下线
        deviceChannelManager.cascadeOffline(event.deviceId());
        log.info("设备离线 + 通道级联下线, deviceId={}", event.deviceId());
        publishVisual("device.offline", event.deviceId(), null, null);
    }

    /**
     * 远程地址变更：payload 为 RemoteAddressInfo（ip/port）。
     */
    private void handleRemoteAddressChanged(DeviceEvent event) {
        Map<String, Object> payload = event.payload();
        if (payload == null) {
            return;
        }
        String ip = stringValue(payload.get("ip"));
        Integer port = intValue(payload.get("port"));
        if (ip != null && port != null) {
            deviceRegisterService.updateRemoteAddress(event.deviceId(), ip, port);
            log.info("设备远程地址变更, deviceId={}, ip={}, port={}", event.deviceId(), ip, port);
        }
    }

    // ================================
    // Notify 处理
    // ================================

    /**
     * 心跳：刷新 keepaliveTime 并置 ONLINE（Phase 2a：使用心跳合并优化）。
     * <p>
     * 通过 {@link DeviceManager#patchLivenessWithCoalesce} 实现 30s 窗口内的本地合并：
     * <ul>
     *   <li>首次心跳或超出 30s → 写 DB + 刷缓存</li>
     *   <li>30s 内重复心跳 → 仅刷缓存，跳过 DB 写（减少写放大）</li>
     * </ul>
     * </p>
     */
    private void handleKeepalive(DeviceEvent event) {
        DeviceKeepLiveNotify notify = toEntity(event.payload(), DeviceKeepLiveNotify.class);
        String deviceId = notify != null && notify.getDeviceId() != null ? notify.getDeviceId() : event.deviceId();
        if (deviceId != null) {
            // Phase 2a：使用心跳合并版本，减少 30s 内的重复 DB 写
            LocalDateTime keepaliveTime = LocalDateTime.now();
            deviceManager.patchLivenessWithCoalesce(deviceId, DeviceConstant.Status.ONLINE, keepaliveTime);
            log.debug("设备心跳, deviceId={}", deviceId);
            /* SSE device.keepalive：≥5s 节流，避免高频心跳刷屏 */
            long now = System.currentTimeMillis();
            Long last = keepaliveLastSseMs.get(deviceId);
            if (last == null || now - last >= KEEPALIVE_SSE_THROTTLE_MS) {
                keepaliveLastSseMs.put(deviceId, now);
                publishVisual("device.keepalive", deviceId, null, null);
            }
        }
    }

    /**
     * 媒体状态通知：媒体发送结束等价于会话结束。
     */
    private void handleMediaStatus(DeviceEvent event) {
        MediaStatusNotify notify = toEntity(event.payload(), MediaStatusNotify.class);
        String notifyType = notify != null ? notify.getNotifyType() : null;
        if (event.deviceId() != null) {
            mediaSessionManager.onMediaStatus(event.deviceId(), notifyType);
        }
    }

    // ================================
    // Response 处理
    // ================================

    /**
     * 目录响应：批量幂等 upsert 通道（1.0.4：改调 batchUpsertWithStatus，显式落 status/lastSeenTime）。
     */
    private void handleCatalog(DeviceEvent event) {
        DeviceResponse catalog = toEntity(event.payload(), DeviceResponse.class);
        if (catalog == null || catalog.getDeviceItemList() == null || catalog.getDeviceItemList().isEmpty()) {
            log.info("目录响应为空, deviceId={}", event.deviceId());
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        List<DeviceItem> items = catalog.getDeviceItemList();
        List<DeviceChannelDTO> channels = new java.util.ArrayList<>(items.size());
        for (DeviceItem item : items) {
            if (item == null || item.getDeviceId() == null) continue;
            DeviceChannelDTO dto = new DeviceChannelDTO();
            dto.setDeviceId(event.deviceId());
            dto.setChannelId(item.getDeviceId());
            dto.setName(item.getName());
            dto.setStatus(mapItemStatus(item.getStatus()));  // "ON"→1, "OFF"→0, null→null
            dto.setLastSeenTime(now);
            dto.setStatusSource("CATALOG");
            DeviceChannelDTO.ExtendInfo extendInfo = new DeviceChannelDTO.ExtendInfo();
            extendInfo.setChannelInfo(JSON.toJSONString(item));
            dto.setExtendInfo(extendInfo);
            channels.add(dto);
        }
        if (!channels.isEmpty()) {
            deviceChannelManager.batchUpsertWithStatus(event.deviceId(), channels);
        }
        log.info("目录响应处理完成, deviceId={}, 通道数={}", event.deviceId(), channels.size());
        publishVisual("device.catalog", event.deviceId(), "channelCount", channels.size());
        // 级联桥接：逐通道发本地变更事件，供 CascadeEventBridge 主动 NOTIFY 推送已订阅 Catalog 的上级
        for (DeviceChannelDTO ch : channels) {
            String event4Cascade = ch.getStatus() != null && ch.getStatus() == DeviceConstant.Status.OFFLINE ? "OFF" : "ON";
            eventPublisher.publishEvent(new io.github.lunasaw.voglander.common.event.LocalChannelChangeEvent(
                event.deviceId(), ch.getChannelId(), event4Cascade));
        }
    }

    /** "ON"/"ONLINE"→1, "OFF"/"OFFLINE"→0, 其他/null→null（保持原值不覆盖） */
    private Integer mapItemStatus(String s) {
        if (s == null) return null;
        String up = s.trim().toUpperCase();
        if ("ON".equals(up) || "ONLINE".equals(up)) return DeviceConstant.Status.ONLINE;
        if ("OFF".equals(up) || "OFFLINE".equals(up)) return DeviceConstant.Status.OFFLINE;
        return null;
    }

    /**
     * 设备信息响应：更新设备扩展信息。
     */
    private void handleDeviceInfo(DeviceEvent event) {
        DeviceInfo info = toEntity(event.payload(), DeviceInfo.class);
        if (info == null) {
            return;
        }
        DeviceInfoReq req = new DeviceInfoReq();
        req.setDeviceId(event.deviceId());
        if ("OK".equalsIgnoreCase(info.getResult())) {
            req.setDeviceName(info.getDeviceName());
        }
        req.setDeviceInfo(JSON.toJSONString(info));
        deviceRegisterService.updateDeviceInfo(req);
        log.info("设备信息更新, deviceId={}, model={}", event.deviceId(), info.getModel());
        publishVisual("device.info", event.deviceId(), Map.of("manufacturer", java.util.Objects.toString(info.getManufacturer(), ""),
            "model", java.util.Objects.toString(info.getModel(), ""), "firmware", java.util.Objects.toString(info.getFirmware(), "")));
    }

    // ================================
    // S3：完整设备操作响应回填（5 类核心 + ConfigDownload）
    // payload Map 即响应实体扁平化（forwarder JSON 往返），toEntity 直接反序列化；
    // 快照统一回填 tb_device.extend 子字段（FastJSON 原样序列化，不手映射）；按既有约定推 device.* SSE。
    // ================================

    /**
     * 设备状态响应：回填 extend.deviceStatus，并按 online 字段刷新设备状态。
     */
    private void handleDeviceStatus(DeviceEvent event) {
        DeviceStatus st = toEntity(event.payload(), DeviceStatus.class);
        if (st == null) {
            return;
        }
        deviceManager.patchExtendInfo(event.deviceId(), ext -> ext.setDeviceStatus(JSON.toJSONString(st)));
        log.info("设备状态回填, deviceId={}, online={}", event.deviceId(), st.getOnline());
        publishVisual("device.status", event.deviceId(), "online", st.getOnline() != null ? st.getOnline() : "");
    }

    /**
     * 云台位置响应：回填 extend.ptzPosition。
     */
    private void handlePtzPosition(DeviceEvent event) {
        PTZPositionResponse pos = toEntity(event.payload(), PTZPositionResponse.class);
        if (pos == null) {
            return;
        }
        deviceManager.patchExtendInfo(event.deviceId(), ext -> ext.setPtzPosition(JSON.toJSONString(pos)));
        log.info("云台位置回填, deviceId={}, pan={}, tilt={}", event.deviceId(), pos.getPan(), pos.getTilt());
        publishVisual("device.ptz_position", event.deviceId(), "pan", pos.getPan());
    }

    /**
     * 预置位响应：回填 extend.presets。
     */
    private void handlePreset(DeviceEvent event) {
        PresetQueryResponse preset = toEntity(event.payload(), PresetQueryResponse.class);
        if (preset == null) {
            return;
        }
        deviceManager.patchExtendInfo(event.deviceId(), ext -> ext.setPresets(JSON.toJSONString(preset)));
        log.info("预置位回填, deviceId={}", event.deviceId());
        Integer total = preset.getPresetList() == null ? null : preset.getPresetList().getNum();
        publishVisual("device.preset", event.deviceId(), Map.of("sn", java.util.Objects.toString(preset.getSn(), ""),
            "sumNum", total == null ? 0 : total));
    }

    /**
     * 设备配置响应：回填 extend.config。
     */
    private void handleConfig(DeviceEvent event) {
        DeviceConfigResponse cfg = toEntity(event.payload(), DeviceConfigResponse.class);
        if (cfg == null) {
            return;
        }
        deviceManager.patchExtendInfo(event.deviceId(), ext -> ext.setConfig(JSON.toJSONString(cfg)));
        log.info("设备配置回填, deviceId={}, result={}", event.deviceId(), cfg.getResult());
        publishVisual("device.config", event.deviceId(), "result", cfg.getResult() != null ? cfg.getResult() : "");
    }

    /**
     * 配置下载响应：回填 extend.configDownload（与 Config 不同实体）。
     */
    private void handleConfigDownload(DeviceEvent event) {
        DeviceConfigDownloadResponse cfg = toEntity(event.payload(), DeviceConfigDownloadResponse.class);
        if (cfg == null) {
            return;
        }
        deviceManager.patchExtendInfo(event.deviceId(), ext -> ext.setConfigDownload(JSON.toJSONString(cfg)));
        log.info("配置下载回填, deviceId={}, result={}", event.deviceId(), cfg.getResult());
        // Signal only metadata. The caller reads the matching snapshot with its existing device-list permission.
        String section = cfg.getBasicParam() != null ? "BASIC" : cfg.getVideoParamAttribute() != null ? "VIDEO"
            : event.payload().containsKey("audioParam") ? "AUDIO" : "";
        publishVisual("device.config_download", event.deviceId(), Map.of("result", java.util.Objects.toString(cfg.getResult(), ""),
            "sn", java.util.Objects.toString(cfg.getSn(), ""), "configType", section));
    }

    /**
     * 录像查询结果响应：列表型数据走 RedisCache（不塞 extend），key=(deviceId, sn)；推 SSE 通知前端拉取。
     */
    private void handleRecordInfo(DeviceEvent event) {
        DeviceRecord record = toEntity(event.payload(), DeviceRecord.class);
        if (record == null) {
            return;
        }
        // DeviceRecord 无 sn 字段，sn 取入站事件 correlationId
        String sn = event.correlationId();
        recordInfoCacheManager.put(event.deviceId(), sn, JSON.toJSONString(record));
        log.info("录像结果缓存, deviceId={}, sn={}, sumNum={}", event.deviceId(), sn, record.getSumNum());
        publishVisual("device.recordinfo", event.deviceId(), "sumNum", record.getSumNum());
        // 级联桥接：发本地录像响应事件，供 CascadeRecordService 找回上级请求并主动回包（C6）
        eventPublisher.publishEvent(new io.github.lunasaw.voglander.common.event.LocalRecordInfoEvent(
            event.deviceId(), JSON.toJSONString(record)));
    }

    private void publishReceipt(String topic, DeviceEvent event) {
        if (event.payload() == null || event.payload().isEmpty()) return;
        Map<String, Object> data = new HashMap<>();
        String target = stringValue(event.payload().get("deviceId"));
        if (target != null && !target.equals(event.deviceId())) {
            if (!"device.control".equals(topic) || !"PTZCmd".equals(event.payload().get("controlType"))
                || deviceChannelManager.getDtoByDeviceId(event.deviceId(), target) == null) return;
            data.put("channelId", target);
        }
        if (event.correlationId() != null) data.put("sn", event.correlationId());
        for (String field : java.util.List.of("result", "sumNum", "controlType")) {
            Object value = event.payload().get(field);
            if (value instanceof String || value instanceof Number) data.put(field, value);
        }
        publishVisual(topic, event.deviceId(), data);
    }

    /** 单次查询与订阅共用位置写入，只有 NOTIFY 才更新订阅的最近通知时间。 */
    private void handleMobilePosition(DeviceEvent event, boolean notification) {
        io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify pos =
            toEntity(event.payload(), io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify.class);
        if (pos == null) return;
        if (pos.getLongitude() == null || pos.getLatitude() == null ||
                "ERROR".equalsIgnoreCase(stringValue(event.payload().get("result")))) {
            if (!notification) publishVisual("device.mobileposition", event.deviceId(), "result", "ERROR");
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        // 落库（轨迹）；经纬度 Double → String（null 安全）
        devicePositionManager.record(event.deviceId(), null,
            nzStr(pos.getLongitude()), nzStr(pos.getLatitude()), nzStr(pos.getSpeed()),
            nzStr(pos.getDirection()), nzStr(pos.getAltitude()), parsePositionTime(pos.getTime()));
        if (notification) subscriptionTouch(event.deviceId(), SubscriptionConstant.Type.MOBILE_POSITION, now);
        String position = (pos.getLongitude() != null ? pos.getLongitude() : "")
            + "," + (pos.getLatitude() != null ? pos.getLatitude() : "");
        log.info("移动位置通知, deviceId={}, position={}", event.deviceId(), position);
        publishVisual("device.mobileposition", event.deviceId(), Map.of("position", position, "source", notification ? "NOTIFY" : "QUERY"));
        if (!notification) return;
        // 级联桥接：发本地位置事件，供 CascadeEventBridge 主动 NOTIFY 推送已订阅 MobilePosition 的上级
        eventPublisher.publishEvent(new io.github.lunasaw.voglander.common.event.LocalMobilePositionEvent(
            event.deviceId(), null, pos.getTime(),
            nzStr(pos.getLongitude()), nzStr(pos.getLatitude()), nzStr(pos.getSpeed()),
            nzStr(pos.getDirection()), nzStr(pos.getAltitude())));
    }

    /**
     * 目录变更通知（{@code Response.NotifyUpdate}，载 {@code DeviceOtherUpdateNotify}）。
     * <p>
     * 设备目录变更时主动推送，按标准 Event ∈ {ON, OFF, ADD, DEL, UPDATE} 更新通道状态。
     * 设备/通道为独立 20 位国标编码，通道按 {@code DeviceID} 定位，不做前缀猜测（CLAUDE.md 协议合规铁律）。
     * </p>
     */
    private void handleCatalogNotifyUpdate(DeviceEvent event) {
        io.github.lunasaw.gb28181.common.entity.notify.DeviceOtherUpdateNotify notify =
            toEntity(event.payload(), io.github.lunasaw.gb28181.common.entity.notify.DeviceOtherUpdateNotify.class);
        if (notify == null || notify.getDeviceItemList() == null) {
            log.info("目录变更通知为空, deviceId={}", event.deviceId());
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        int changes = 0;
        for (io.github.lunasaw.gb28181.common.entity.notify.DeviceOtherUpdateNotify.OtherItem item : notify.getDeviceItemList()) {
            if (item == null || item.getDeviceId() == null) {
                continue;
            }
            String evt = item.getEvent() == null ? "" : item.getEvent().trim().toUpperCase();
            switch (evt) {
                case "ON":
                case "ADD":
                case "UPDATE":
                    deviceChannelManager.patchChannelStatus(event.deviceId(), item.getDeviceId(),
                        DeviceConstant.Status.ONLINE, now, "CATALOG_NOTIFY");
                    changes++;
                    break;
                case "OFF":
                    deviceChannelManager.patchChannelStatus(event.deviceId(), item.getDeviceId(),
                        DeviceConstant.Status.OFFLINE, now, "CATALOG_NOTIFY");
                    changes++;
                    break;
                case "DEL":
                    try {
                        deviceChannelManager.deleteDeviceChannel(event.deviceId(), item.getDeviceId());
                        changes++;
                    } catch (Exception e) {
                        log.warn("目录变更删除通道失败, deviceId={}, channelId={}, 错误={}",
                            event.deviceId(), item.getDeviceId(), e.getMessage());
                    }
                    break;
                default:
                    log.debug("未知目录变更事件 event={}, channelId={}", evt, item.getDeviceId());
            }
        }
        subscriptionTouch(event.deviceId(), SubscriptionConstant.Type.CATALOG, now);
        log.info("目录变更通知处理完成, deviceId={}, 变更数={}", event.deviceId(), changes);
        publishVisual("device.catalog_notify", event.deviceId(), "changes", changes);
    }

    private void handleAlarm(DeviceEvent event) {
        RuntimeException legacyFailure = null;
        try {
            handleLegacyAlarm(event);
        } catch (RuntimeException ex) {
            legacyFailure = ex;
            log.warn("旧告警分支处理异常, type={}", ex.getClass().getSimpleName());
        }
        handleMotionEventV1(event);
        if (legacyFailure != null) {
            throw legacyFailure;
        }
    }

    private void handleLegacyAlarm(DeviceEvent event) {
        Map<String, Object> ap = event.payload() != null ? event.payload() : java.util.Collections.emptyMap();
        AlarmDTO dto = new AlarmDTO();
        // GB alarm XML targets the channel. Resolve the parent only from the authenticated registration.
        var source = event.ingress() instanceof GbRegistrationBindings.Alarm alarm
            ? GbRegistrationBindings.boundSource(alarm.receipt()) : null;
        String deviceId = source != null ? source.deviceId() : event.deviceId();
        String channelId = source != null ? source.channelId() : stringValue(ap.get("channelId"));
        Object nestedType = ap.get("info") instanceof Map<?, ?> info ? info.get("alarmType") : null;
        dto.setDeviceId(deviceId);
        dto.setChannelId(channelId);
        dto.setAlarmType(intValue(ap.getOrDefault("alarmType", nestedType)));
        dto.setAlarmLevel(intValue(ap.getOrDefault("alarmLevel", ap.get("alarmPriority"))));
        LocalDateTime at = parsePositionTime(stringValue(ap.get("alarmTime")));
        dto.setAlarmTime(at == null ? LocalDateTime.now() : at);
        dto.setDescription(stringValue(ap.getOrDefault("description", ap.get("alarmDescription"))));
        Long id = alarmManager.add(dto);
        subscriptionTouch(deviceId, SubscriptionConstant.Type.ALARM, LocalDateTime.now());
        log.info("告警落库, id={}", id);
        // 推 SSE alarm.new（通过 ApplicationEventPublisher 解耦）
        eventPublisher.publishEvent(new io.github.lunasaw.voglander.common.event.AlarmCreatedEvent(deviceId, ap));
    }

    private void handleMotionEventV1(DeviceEvent event) {
        if (!motionIngestionEnabled || motionSignalNormalizer == null || deviceSignalIngestPort == null) {
            countMotion(MotionDelivery.DISABLED);
            return;
        }
        try {
            var normalized = motionSignalNormalizer.normalize(event);
            if (normalized.isEmpty()) {
                countMotion(MotionDelivery.NOT_NORMALIZED);
                return;
            }
            var signal = normalized.get();
            var result = deviceSignalIngestPort.ingestWhileCurrent(signal,
                () -> motionIngestionEnabled && event.ingress() instanceof GbRegistrationBindings.Alarm alarm
                    && GbRegistrationBindings.boundSource(alarm.receipt()) != null);
            countMotion(MotionDelivery.valueOf(result.status().name()));
            if (result.status() == DeviceSignalIngestResult.Status.RETRYABLE_FAILURE) {
                log.error("device_event_delivery protocol=GB28181 stage=write outcome=retry_exhausted registrationDigest={}",
                    DeviceEventDiagnostics.sha256RawUtf8(signal.registrationId()));
            }
        } catch (RuntimeException failure) {
            countMotion(MotionDelivery.UNEXPECTED_FAILURE);
            log.warn("device_event_delivery protocol=GB28181 stage=ingest outcome=exception type={}",
                failure.getClass().getSimpleName());
        }
    }

    /**
     * 轻量更新订阅 last_notify_time（收到该类通知时调用），失败不影响主流程。
     */
    private void subscriptionTouch(String deviceId, SubscriptionConstant.Type type, LocalDateTime when) {
        try {
            subscriptionManager.touchLastNotify(deviceId, type, when);
        } catch (Exception e) {
            log.warn("更新订阅通知时间失败, type={}, error={}", type, e.getClass().getSimpleName());
        }
    }

    // ================================
    // payload 工具方法（FastJSON2）
    // ================================

    /**
     * 将 payload Map 经 FastJSON2 正反序列化转换为目标实体（项目类型转换规范）。
     */
    private <T> T toEntity(Map<String, Object> payload, Class<T> clazz) {
        if (payload == null || payload.isEmpty()) {
            return null;
        }
        try {
            return JSON.parseObject(JSON.toJSONString(payload), clazz);
        } catch (Exception e) {
            log.warn("payload 转换为 {} 失败: {}", clazz.getSimpleName(), e.getMessage());
            return null;
        }
    }

    private int intFromPayload(DeviceEvent event, String key) {
        Map<String, Object> payload = event.payload();
        Integer v = payload != null ? intValue(payload.get(key)) : null;
        return v != null ? v : 0;
    }

    private Integer intValue(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number) {
            return ((Number) o).intValue();
        }
        try {
            return Integer.parseInt(o.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String stringValue(Object o) {
        return o != null ? o.toString() : null;
    }

    /**
     * Double → String（null 返回 null），用于位置字段存 VARCHAR 列。
     */
    private String nzStr(Object o) {
        return o != null ? String.valueOf(o) : null;
    }

    /**
     * 解析设备上报的定位时间字符串为 LocalDateTime（容错，解析失败返回 null）。
     * <p>
     * GB28181 时间通常为 ISO 本地格式（yyyy-MM-ddTHH:mm:ss）。
     * </p>
     */
    private LocalDateTime parsePositionTime(String time) {
        if (time == null || time.trim().isEmpty()) {
            return null;
        }
        try {
            var parsed = java.time.format.DateTimeFormatter.ISO_DATE_TIME.parseBest(time.trim(),
                java.time.OffsetDateTime::from, LocalDateTime::from);
            return parsed instanceof java.time.OffsetDateTime absolute
                ? absolute.atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime() : LocalDateTime.from(parsed);
        } catch (Exception e) {
            log.debug("解析定位时间失败, time={}", time);
            return null;
        }
    }

    /**
     * 将 payload 中的时间值（毫秒时间戳 / Date 序列化）转换为 LocalDateTime。
     */
    private LocalDateTime epochToLocalDateTime(Object o) {
        if (o == null) {
            return null;
        }
        try {
            long epochMs;
            if (o instanceof Number) {
                epochMs = ((Number) o).longValue();
            } else {
                epochMs = Long.parseLong(o.toString());
            }
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 发布 SSE 可视化事件（device.* / session.*）。
     *
     * @param topic    SSE 主题
     * @param deviceId 设备 ID（可 null）
     * @param extraKey 额外字段名（可 null）
     * @param extraVal 额外字段值（可 null）
     */
    private void publishVisual(String topic, String deviceId, String extraKey, Object extraVal) {
        publishVisual(topic, deviceId, extraKey == null ? Map.of() : Map.of(extraKey, extraVal == null ? "" : extraVal));
    }

    private void publishVisual(String topic, String deviceId, Map<String, Object> fields) {
        Map<String, Object> data = new HashMap<>(fields);
        if (deviceId != null) data.put("deviceId", deviceId);
        data.put("ts", System.currentTimeMillis());
        eventPublisher.publishEvent(new SseRelayEvent(topic, data));
    }
}
