package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.gb28181.common.entity.query.DeviceQuery;
import io.github.lunasaw.gb28181.common.entity.query.DeviceRecordQuery;
import io.github.lunasaw.gb28181.common.entity.query.DeviceConfigDownload;
import io.github.lunasaw.gb28181.common.entity.query.MobilePositionQuery;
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
 * <p>
 * 框架要求此 Bean 唯一（{@code ObjectProvider#getIfUnique()}）。
 * Lab 模式（{@code voglander.protocol-lab.enabled=true}）时由 LabQueryListener 替代，
 * 本 Bean 不注册，避免唯一约束冲突。
 * </p>
 */
@Slf4j
@Component
@ConditionalOnExpression(
    "${sip.client.enabled:false} and not ${voglander.protocol-lab.enabled:false}"
)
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
        resp.setSumNum(items.size());
        resp.setDeviceItemList(items);
        log.info("响应目录查询: platformId={}, channelCount={}", platformId, items.size());
        return resp;
    }

    /** 设备信息查询：返回本平台基础信息 */
    @Override
    public DeviceInfo onDeviceInfoQuery(String platformId, DeviceQuery query) {
        DeviceInfo info = new DeviceInfo(CmdTypeEnum.DEVICE_INFO.getType(), query.getSn(), query.getDeviceId());
        info.setManufacturer("Voglander");
        info.setModel("CascadePlatform");
        info.setFirmware("v1.0.4");
        return info;
    }

    /** 设备状态查询：平台自身始终在线 */
    @Override
    public DeviceStatus onDeviceStatusQuery(String platformId, DeviceQuery query) {
        DeviceStatus status = new DeviceStatus(CmdTypeEnum.DEVICE_STATUS.getType(), query.getSn(), query.getDeviceId());
        status.setOnline("ONLINE");
        return status;
    }

    private DeviceItem toDeviceItem(CascadeChannelDTO channel, String status) {
        if (status == null) return null;
        DeviceItem item = new DeviceItem();
        item.setDeviceId(channel.getCascadeChannelId());
        item.setName(channel.getCascadeName() != null ? channel.getCascadeName() : channel.getLocalChannelId());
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

    /**
     * 移动位置查询（C11）：级联平台自身非移动设备，返回 null（框架回 404/不回包），
     * 由上级订阅真实移动设备位置走 {@link CascadeNotifyPublisher} 主动推送。
     */
    @Override
    public MobilePositionNotify onMobilePositionQuery(String platformId, MobilePositionQuery query) {
        log.info("收到移动位置查询(平台自身无位置, 不应答): platformId={}", platformId);
        return null;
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
