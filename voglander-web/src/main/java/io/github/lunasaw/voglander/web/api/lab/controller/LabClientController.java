package io.github.lunasaw.voglander.web.api.lab.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipClientProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabChannelHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabCommandState;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabPushProperties;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSessionHolder;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabKeepaliveScheduler;
import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.web.api.lab.domain.LabAlarmPushReq;
import io.github.lunasaw.voglander.web.api.lab.domain.LabCatalogPushReq;
import io.github.lunasaw.voglander.web.api.lab.domain.LabDeviceInfoPushReq;
import io.github.lunasaw.voglander.web.api.lab.domain.LabKeepaliveAutoReq;
import io.github.lunasaw.voglander.web.api.lab.domain.LabPushConfigReq;
import io.github.lunasaw.voglander.web.api.lab.domain.LabPushStartReq;
import io.github.lunasaw.voglander.web.api.lab.domain.LabRegisterReq;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * GB28181 协议验证台 — 客户端（设备 UA）控制台。
 * 仅在 {@code voglander.protocol-lab.enabled=true} 时注册，生产 profile 不激活。
 */
@Slf4j
@RestController
@RequestMapping(ApiConstant.API_INDEX_V1 + "/lab/client")
@Tag(name = "协议验证台 - 设备端")
@ConditionalOnProperty(name = "voglander.protocol-lab.enabled", havingValue = "true")
public class LabClientController {

    @Autowired private LabSipClient              labSipClient;
    @Autowired private LabKeepaliveScheduler     labKeepaliveScheduler;
    @Autowired private LabSessionHolder          labSessionHolder;
    @Autowired private LabChannelHolder          labChannelHolder;
    @Autowired private LabCommandState           commandState;
    @Autowired private LabMediaPushService       labMediaPushService;
    @Autowired private LabPushProperties         pushProps;
    @Autowired private VoglanderSipClientProperties clientProps;
    @Autowired private VoglanderSipServerProperties serverProps;

    @Value("${voglander.protocol-lab.managed-local:false}") private boolean managedLocal;

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    @PostMapping("/register")
    @Operation(summary = "设备主动注册（可带目标平台/身份覆盖；不带=自环）")
    public AjaxResult<Void> register(@RequestBody(required = false) LabRegisterReq req) {

        if (req != null && LabSessionHolder.hasOverride(req.getServerId(), req.getServerIp(), req.getServerPort(),
            req.getServerDomain(), req.getTransport(), req.getClientId(), req.getClientPassword())) {
            if (managedLocal) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "本站协议验证台只支持内置回环设备");
            labSessionHolder.apply(new LabSessionHolder.Snapshot(
                req.getServerId(), req.getServerIp(), req.getServerPort(),
                req.getServerDomain(), req.getTransport(),
                req.getClientId(), req.getClientPassword()));
        } else {
            labSessionHolder.reset();   // 不填参数 = 自环
        }
        if (managedLocal && req != null && (req.getExpires() < 0 || req.getExpires() > 3600)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "注册有效期不得超过一小时");
        }
        labSipClient.register(req != null ? req.getExpires() : 3600);
        return AjaxResult.success();
    }

    @PostMapping("/unregister")
    @Operation(summary = "设备注销（expires=0），同时 holder 重置回自环")
    public AjaxResult<Void> unregister() {
        labSipClient.register(0);
        labSessionHolder.reset();
        return AjaxResult.success();
    }

    @PostMapping("/keepalive")
    @Operation(summary = "发送单次心跳")
    public AjaxResult<Void> keepalive() {
        labSipClient.keepalive();
        return AjaxResult.success();
    }

    @PostMapping("/keepalive/auto")
    @Operation(summary = "周期心跳开关")
    public AjaxResult<Map<String, Object>> keepaliveAuto(@RequestBody(required = false) LabKeepaliveAutoReq req) {
        boolean enabled = req != null && req.isEnabled();
        int interval = req != null ? req.getIntervalSec() : 30;
        labKeepaliveScheduler.setAuto(enabled, interval);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("enabled", labKeepaliveScheduler.isEnabled());
        state.put("intervalSec", labKeepaliveScheduler.getIntervalSec());
        return AjaxResult.success(state);
    }

    @PostMapping("/catalog/push")
    @Operation(summary = "主动上报目录，并更新被查询时回应的通道配置")
    public AjaxResult<Void> pushCatalog(@RequestBody(required = false) LabCatalogPushReq req) {
        int count = req != null ? req.getChannelCount() : LabChannelHolder.DEFAULT_COUNT;
        if (managedLocal && (count < 1 || count > 8)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "内置验证设备最多八个通道");
        }
        // 默认 name 对齐 LabChannelHolder.DEFAULT_NAME_PREFIX("Lab-ch")，
        // 否则点一次默认上报会把被动回应通道名从 Lab-ch1 改成 Lab-Channel1
        String name = (req != null && StringUtils.isNotBlank(req.getCatalogName()))
            ? req.getCatalogName() : LabChannelHolder.DEFAULT_NAME_PREFIX;
        labChannelHolder.update(count, name);   // 被动回应同步用此配置
        labSipClient.pushCatalog(count, name);
        return AjaxResult.success();
    }

    @PostMapping("/device-info/push")
    @Operation(summary = "主动上报设备信息")
    public AjaxResult<Void> pushDeviceInfo(@RequestBody(required = false) LabDeviceInfoPushReq req) {
        String mfr   = (req != null && req.getManufacturer() != null) ? req.getManufacturer() : "Voglander";
        String model = (req != null && req.getModel() != null)        ? req.getModel()        : "LabDevice";
        String fw    = (req != null && req.getFirmware() != null)      ? req.getFirmware()     : "v1.0.6";
        labSipClient.pushDeviceInfo(mfr, model, fw);
        return AjaxResult.success();
    }

    @PostMapping("/alarm/push")
    @Operation(summary = "主动上报告警")
    public AjaxResult<Void> pushAlarm(@RequestBody(required = false) LabAlarmPushReq req) {
        if (managedLocal) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "正式单站禁止向真实告警库注入演练告警");
        labSipClient.pushAlarm(
            req != null ? req.getAlarmType() : 1,
            req != null ? req.getPriority()  : 1,
            req != null ? req.getChannelId() : null);
        return AjaxResult.success();
    }

    @PostMapping("/push/start")
    @Operation(summary = "模拟推流：用 ffmpeg 把视频推到最近一次 INVITE 的收流目标")
    public AjaxResult<Object> pushStart(@RequestBody(required = false) LabPushStartReq req) {
        if (managedLocal && req != null && (req.getFfmpegPath() != null || req.getMediaFile() != null || req.getZlmMode() != null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "本站协议验证台只允许使用内置素材和推流配置");
        }
        try {
            return AjaxResult.success(safePush(labMediaPushService.startPush(
                null,
                req != null ? req.getFfmpegPath() : null,
                req != null ? req.getMediaFile() : null,
                req != null ? req.getZlmMode() : null)));
        } catch (LabMediaPushService.MissingInviteTargetException missing) {
            return AjaxResult.error(LabMediaPushService.MissingInviteTargetException.HINT);
        }
    }

    @GetMapping("/push/config")
    @Operation(summary = "查询当前推流运行时配置")
    public AjaxResult<Map<String, Object>> pushConfig() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("zlmMode", labMediaPushService.isZlmModeRuntime());
        return AjaxResult.success(cfg);
    }

    @PostMapping("/push/config")
    @Operation(summary = "更新推流运行时配置（不持久化）")
    public AjaxResult<Map<String, Object>> pushConfigUpdate(@RequestBody LabPushConfigReq req) {
        if (managedLocal) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "本站协议验证台推流配置由部署固定");
        if (req.getZlmMode() != null) {
            labMediaPushService.setZlmModeRuntime(req.getZlmMode());
        }
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("zlmMode", labMediaPushService.isZlmModeRuntime());
        return AjaxResult.success(cfg);
    }

    @PostMapping("/push/stop")
    @Operation(summary = "停止模拟推流")
    public AjaxResult<Object> pushStop() {
        return AjaxResult.success(safePush(labMediaPushService.stop()));
    }

    @GetMapping("/push/status")
    @Operation(summary = "查询当前模拟推流状态")
    public AjaxResult<Object> pushStatus() {
        return AjaxResult.success(safePush(labMediaPushService.status()));
    }

    private Object safePush(LabMediaPushService.PushStatus state) {
        if (!managedLocal || state == null) return state;
        return new ManagedPushState(state.getState(), state.getStartMs());
    }

    record ManagedPushState(String state, long startMs) {}

    @GetMapping("/commands/status")
    @Operation(summary = "读取设备模拟器实际收到的控制指令和应用状态")
    public AjaxResult<Map<String, Map<String, Object>>> commandStatus() {
        return AjaxResult.success(commandState.snapshot());
    }

    @GetMapping("/config")
    @Operation(summary = "返回当前 Lab 身份与端口配置（含 holder 覆盖后的生效值）")
    public AjaxResult<Map<String, Object>> config() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("managedLocal", managedLocal);
        info.put("clientId",   clientProps.getClientId());
        info.put("clientIp",   clientProps.getDomain());
        info.put("clientPort", clientProps.getPort());

        LabSessionHolder.Snapshot s = labSessionHolder.current();
        boolean customized = s != null;
        // 目标返回生效值：holder 优先，否则 sip.server.*
        info.put("serverId",     customized && s.getServerId()     != null ? s.getServerId()     : serverProps.getServerId());
        info.put("serverIp",     managedLocal ? "127.0.0.1" : (customized && s.getServerIp() != null ? s.getServerIp() : serverProps.getIp()));
        info.put("serverPort",   customized && s.getServerPort()   != null ? s.getServerPort()   : serverProps.getPort());
        info.put("serverDomain", customized && s.getServerDomain() != null ? s.getServerDomain() : serverProps.getDomain());
        info.put("transport",    customized && s.getTransport()    != null ? s.getTransport()    : clientProps.getTransport());
        info.put("targetCustomized", customized);

        // 模拟推流配置回显（前端表单初值）
        info.put("pushAuto",      pushProps.isAuto());
        if (!managedLocal) {
            info.put("ffmpegPath", pushProps.getFfmpegPath());
            info.put("mediaFile", pushProps.getMediaFile());
        }
        info.put("pushZlmMode",   labMediaPushService.isZlmModeRuntime());

        info.put("topics", new String[]{
            "device.register","device.online","device.offline","device.keepalive",
            "device.catalog","device.info","device.status","device.ptz_position",
            "device.preset","device.config","device.config_download","device.recordinfo",
            "device.mobileposition","session.invite_ok","session.bye",
            "clientcmd.register.ok","clientcmd.register.fail","clientcmd.register.challenge",
            "clientcmd.ptz","clientcmd.record","clientcmd.reboot","clientcmd.iframe",
            "clientcmd.alarmreset","clientcmd.query.catalog","clientcmd.query.deviceinfo",
            "clientcmd.query.devicestatus","clientcmd.config.basicparam",
            "clientcmd.query.recordinfo","clientcmd.query.configdownload",
            "clientcmd.query.preset","clientcmd.query.mobileposition","clientcmd.query.alarm",
            "clientcmd.broadcast","clientcmd.invite","clientcmd.bye","alarm.new",
            "clientcmd.push.started","clientcmd.push.stopped","clientcmd.push.failed"
        });
        return AjaxResult.success(info);
    }
}
