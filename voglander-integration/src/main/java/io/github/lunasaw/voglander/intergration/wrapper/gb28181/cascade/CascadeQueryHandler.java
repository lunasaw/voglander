package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.gb28181.common.entity.query.DeviceQuery;
import io.github.lunasaw.gb28181.common.entity.query.DeviceRecordQuery;
import io.github.lunasaw.gb28181.common.entity.query.HomePositionQuery;
import io.github.lunasaw.gb28181.common.entity.query.CruiseTrackListQuery;
import io.github.lunasaw.gb28181.common.entity.query.CruiseTrackQuery;
import io.github.lunasaw.gb28181.common.entity.query.SDCardStatusQuery;
import io.github.lunasaw.gb28181.common.entity.query.DeviceConfigDownload;
import io.github.lunasaw.gb28181.common.entity.query.MobilePositionQuery;
import io.github.lunasaw.gb28181.common.entity.query.PTZPositionQuery;
import io.github.lunasaw.gb28181.common.entity.query.PresetQuery;
import io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify;
import io.github.lunasaw.gb28181.common.entity.response.*;
import io.github.lunasaw.gb28181.common.entity.enums.CmdTypeEnum;
import io.github.lunasaw.gbproxy.client.api.QueryListener;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.CascadeRecordRequestManager;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Stage 3 — 响应上级平台的目录/信息/状态查询。
 */
@Slf4j
@Component
@ConditionalOnExpression("${sip.client.enabled:false}")
public class CascadeQueryHandler implements QueryListener {

    @Autowired(required = false)
    private CascadeQueryDetails details;

    private final CascadeChannelManager  cascadeChannelManager;
    private final CascadePlatformManager cascadePlatformManager;
    private final CascadeRecordRequestManager cascadeRecordRequestManager;
    private final ChannelArchiveCommand channelArchiveCommand;
    private final List<CascadeArchiveSource> archiveSources;

    @Autowired
    public CascadeQueryHandler(CascadeChannelManager channels, CascadePlatformManager platforms,
                               CascadeRecordRequestManager requests, ChannelArchiveCommand command,
                               List<CascadeArchiveSource> archiveSources) {
        this.cascadeChannelManager = channels;
        this.cascadePlatformManager = platforms;
        this.cascadeRecordRequestManager = requests;
        this.channelArchiveCommand = command;
        this.archiveSources = archiveSources;
    }

    public CascadeQueryHandler(CascadeChannelManager channels, CascadePlatformManager platforms,
                               CascadeRecordRequestManager requests, ChannelArchiveCommand command,
                               DeviceManager devices, List<CascadeArchiveSource> archiveSources) {
        this(channels, platforms, requests, command, archiveSources);
    }

    /** 目录查询：返回本平台对上级暴露的通道列表 */
    @Override
    public DeviceResponse onCatalogQuery(String platformId, DeviceQuery query) {
        var response = visibleCatalog(platformId, query);
        if (response != null) log.info("响应目录查询: platformId={}, channelCount={}", platformId, response.getSumNum());
        return response;
    }

    private DeviceResponse visibleCatalog(String platformId, DeviceQuery query) {
        var upper = details == null ? null : details.upper(platformId);
        if (details != null && upper == null) return null;
        List<CascadeChannelDTO> channels = cascadeChannelManager.listByPlatformId(platformId);
        DeviceResponse resp = new DeviceResponse(CmdTypeEnum.CATALOG.getType(), query.getSn(), query.getDeviceId());
        var aliases = details == null ? java.util.Map.<String, Long>of() : channels.stream()
            .map(CascadeChannelDTO::getCascadeChannelId).filter(java.util.Objects::nonNull)
            .collect(Collectors.groupingBy(id -> id, Collectors.counting()));
        List<DeviceItem> items = channels.stream()
            .filter(c -> c.getEnabled() != null && c.getEnabled() == 1)
            .filter(c -> details == null || c.getCascadeChannelId() != null && aliases.get(c.getCascadeChannelId()) == 1L
                && (details.self(upper, query.getDeviceId()) || c.getCascadeChannelId().equals(query.getDeviceId())))
            .map(c -> toDeviceItem(c, details == null ? "ON" : details.status(platformId, c)))
            .filter(java.util.Objects::nonNull)
            .collect(Collectors.toList());
        if (upper != null) items.forEach(item -> item.setParentId(upper.getLocalClientId()));
        resp.setSumNum(items.size());
        resp.setDeviceItemList(items);
        return resp;
    }

    /** 设备信息查询：返回本平台基础信息 */
    @Override
    public DeviceInfo onDeviceInfoQuery(String platformId, DeviceQuery query) {
        DeviceInfo info = new DeviceInfo(CmdTypeEnum.DEVICE_INFO.getType(), query.getSn(), query.getDeviceId());
        info.setDeviceName("Voglander");
        info.setResult("OK");
        var visible = visibleCatalog(platformId, query);
        if (visible == null) return null;
        info.setChannel(visible.getSumNum());
        info.setManufacturer("Voglander");
        info.setModel("CascadePlatform");
        info.setFirmware("v1.0.4");
        return info;
    }

    /** 设备状态查询：平台自身始终在线 */
    @Override
    public DeviceStatus onDeviceStatusQuery(String platformId, DeviceQuery query) {
        DeviceStatus status = new DeviceStatus(CmdTypeEnum.DEVICE_STATUS.getType(), query.getSn(), query.getDeviceId());
        if (details != null) {
            var peer = details.upper(platformId);
            if (peer == null) return null;
            if (!details.self(peer, query.getDeviceId())) {
                var channel = cascadeChannelManager.getByPlatformAndCascadeChannelId(platformId, query.getDeviceId());
                String state = details.status(platformId, channel);
                if (state == null) return null;
                if (!"ON".equals(state)) {
                    status.setOnline("OFFLINE");
                    status.setStatus("ERROR");
                }
            }
        }
        return status;
    }

    private DeviceItem toDeviceItem(CascadeChannelDTO channel, String status) {
        if (status == null) return null;
        DeviceItem item = new DeviceItem();
        item.setDeviceId(channel.getCascadeChannelId());
        item.setName(channel.getCascadeName() != null ? channel.getCascadeName() : channel.getCascadeChannelId());
        String alias = channel.getCascadeChannelId();
        if (alias != null && alias.matches("[0-9]{20}")) item.setCivilCode(alias.substring(0, 6));
        item.setStatus(status);
        item.setParental(0);
        item.setRegisterWay(1);
        item.setSafetyWay(0);
        return item;
    }

    /**
     * 录像查询（C6）：上级查录像 → 登记请求到 tb_cascade_record_request →
     * 转查真实下级设备 → 真实设备响应到达后由 {@link CascadeRecordService} 主动回包上级。
     */
    @Override
    public DeviceRecord onRecordInfoQuery(String platformId, DeviceRecordQuery query) {
        if (!CascadeInviteAuthorization.activeUpper(cascadePlatformManager.getByPlatformId(platformId))) return null;
        String cascadeChannelId = query.getDeviceId();
        CascadeChannelDTO channel = cascadeChannelManager.getByPlatformAndCascadeChannelId(platformId, cascadeChannelId);
        if (channel == null) {
            log.warn("录像查询找不到级联通道: platformId={}, cascadeChannelId={}", platformId, cascadeChannelId);
            return null; // 框架会自动回 404
        }
        DeviceAgreementEnum target = cascadeChannelManager.forwardingTarget(channel);
        if (target == null) return null;
        if (target == DeviceAgreementEnum.ONVIF_IPC) return onArchiveQuery(channel, query, target.getType());
        if (details != null && !details.connected(channel.getLocalDeviceId())) return null;
        String localSn = channelArchiveCommand.reserveQuerySn();
        Long requestId = cascadeRecordRequestManager.create(platformId, query.getSn(), channel,
            query.getStartTime(), query.getEndTime(), localSn);
        try {
            channelArchiveCommand.sendQuery(channel.getLocalDeviceId(), channel.getLocalChannelId(),
                query.getStartTime(), query.getEndTime(), localSn);
        } catch (RuntimeException error) {
            cascadeRecordRequestManager.markTimeout(requestId);
            return null;
        }
        log.info("录像查询已转发: platformId={}, cascadeChannelId={} → localDeviceId={}",
            platformId, cascadeChannelId, channel.getLocalDeviceId());
        // 返回 null 表示异步响应，框架不立即回包（等待 CascadeRecordService 主动推送）
        return null;
    }

    private DeviceRecord onArchiveQuery(CascadeChannelDTO channel, DeviceRecordQuery query, Integer deviceType) {
        try {
            var adapter = archiveSources.stream().filter(it -> it.supports(deviceType)).findFirst().orElse(null);
            if (adapter == null) return null;
            var windows = adapter.catalog(channel, parseQueryTime(query.getStartTime()), parseQueryTime(query.getEndTime()));
            var records = windows.stream().map(window -> {
                DeviceRecord.RecordItem item = new DeviceRecord.RecordItem();
                item.setDeviceId(channel.getCascadeChannelId());
                item.setName(channel.getCascadeName() == null ? channel.getCascadeChannelId() : channel.getCascadeName());
                item.setStartTime(formatQueryTime(window.from()));
                item.setEndTime(formatQueryTime(window.to()));
                item.setSecrecy("0");
                item.setType("time");
                return item;
            }).toList();
            DeviceRecord reply = new DeviceRecord(CmdTypeEnum.RECORD_INFO.getType(), query.getSn(), channel.getCascadeChannelId());
            reply.setRecordList(records);
            reply.setSumNum(records.size());
            return reply;
        } catch (RuntimeException failure) {
            log.warn("ONVIF 级联录像目录不可用: {}", failure.getClass().getSimpleName());
            return null; // A failure must not be represented as an empty, successful archive catalogue.
        }
    }

    static Instant parseQueryTime(String raw) {
        try { return OffsetDateTime.parse(raw).toInstant(); }
        catch (java.time.format.DateTimeParseException noOffset) {
            var local = LocalDateTime.parse(raw);
            var offsets = ZoneId.systemDefault().getRules().getValidOffsets(local);
            if (offsets.size() != 1) throw new IllegalArgumentException("Ambiguous GB local archive time");
            return local.toInstant(offsets.get(0));
        }
    }

    private static String formatQueryTime(Instant value) {
        return java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")
            .format(LocalDateTime.ofInstant(value.truncatedTo(ChronoUnit.SECONDS), ZoneId.systemDefault()));
    }

    /**
     * 配置下载查询（C11）：平台自身返回原有 OK。开启详情后，授权通道使用下级本次查询结果。
     */
    @Override
    public DeviceConfigResponse onConfigDownloadQuery(String platformId, DeviceConfigDownload query) {
        if (details != null) {
            var upper = details.upper(platformId);
            if (upper == null) return null;
            if (!details.self(upper, query.getDeviceId())) return details.config(upper, query);
        }
        log.info("响应配置下载查询: platformId={}, configType={}", platformId, query.getConfigType());
        return new DeviceConfigResponse(query.getSn(), query.getDeviceId(), "OK");
    }

    @Override
    public DeviceConfigDownloadResponse onConfigDownload(String platformId, DeviceConfigDownload query) {
        var peer = cascadePlatformManager.getByPlatformId(platformId);
        if (!CascadePlatformManager.isActiveUpper(peer)) return null;
        if (!java.util.Objects.equals(query.getDeviceId(), peer.getLocalClientId())) {
            return details == null ? null : details.download(peer, query);
        }
        var response = new DeviceConfigDownloadResponse();
        response.setSn(query.getSn());
        response.setDeviceId(query.getDeviceId());
        response.setResult("ERROR");
        if ("BasicParam".equalsIgnoreCase(query.getConfigType())) {
            response.setBasicParam(new DeviceConfigDownloadResponse.BasicParamConfig("Voglander",
                peer.getRegisterExpires(), peer.getKeepaliveInterval(), CascadeClientScheduler.MISSED_HEARTBEATS));
            response.setResult("OK");
        }
        return response;
    }

    /**
     * 移动位置查询（C11）：级联平台自身非移动设备，返回 null（框架回 404/不回包），
     * 由上级订阅真实移动设备位置走 {@link CascadeNotifyPublisher} 主动推送。
     */
    @Override
    public MobilePositionNotify onMobilePositionQuery(String platformId, MobilePositionQuery query) {
        return details == null ? null : details.mobile(details.upper(platformId), query);
    }

    @Override
    public HomePositionResponse onHomePositionQuery(String platformId, HomePositionQuery query) {
        return details == null ? null : details.home(details.upper(platformId), query);
    }

    @Override
    public CruiseTrackListResponse onCruiseTrackListQuery(String platformId, CruiseTrackListQuery query) {
        return details == null ? null : details.tracks(details.upper(platformId), query);
    }

    @Override
    public CruiseTrackResponse onCruiseTrackQuery(String platformId, CruiseTrackQuery query) {
        return details == null ? null : details.track(details.upper(platformId), query);
    }

    @Override
    public SDCardStatusResponse onSdCardStatusQuery(String platformId, SDCardStatusQuery query) {
        return details == null ? null : details.card(details.upper(platformId), query);
    }

    @Override
    public PTZPositionResponse onPtzPositionQuery(String platformId, PTZPositionQuery query) {
        return details == null ? null : details.ptz(details.upper(platformId), query);
    }

    /**
     * 预置位查询（C11）：上级查通道预置位 → 开启详情时转查授权的下级，平台自身保留空列表。
     */
    @Override
    public PresetQueryResponse onPresetQuery(String platformId, PresetQuery query) {
        if (details != null) {
            var upper = details.upper(platformId);
            if (upper == null) return null;
            if (!details.self(upper, query.getDeviceId())) return details.presets(upper, query);
        }
        log.info("响应预置位查询(空列表): platformId={}, channelId={}", platformId, query.getDeviceId());
        PresetQueryResponse.PresetList presetList =
            new PresetQueryResponse.PresetList(0, java.util.Collections.emptyList());
        return new PresetQueryResponse(query.getSn(), query.getDeviceId(), presetList);
    }
}
