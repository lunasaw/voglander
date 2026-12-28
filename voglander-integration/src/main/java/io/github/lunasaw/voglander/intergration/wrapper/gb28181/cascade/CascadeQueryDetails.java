package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.query.HomePositionQuery;
import io.github.lunasaw.gb28181.common.entity.query.CruiseTrackListQuery;
import io.github.lunasaw.gb28181.common.entity.query.CruiseTrackQuery;
import io.github.lunasaw.gb28181.common.entity.query.SDCardStatusQuery;
import io.github.lunasaw.gb28181.common.entity.response.HomePositionResponse;
import io.github.lunasaw.gb28181.common.entity.response.CruiseTrackListResponse;
import io.github.lunasaw.gb28181.common.entity.response.CruiseTrackResponse;
import io.github.lunasaw.gb28181.common.entity.response.SDCardStatusResponse;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.HomePositionMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.CruiseTrackListMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.CruiseTrackMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.SdCardStatusMessageHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.HomePositionQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.CruiseTrackListQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.CruiseTrackQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.SdCardStatusQueryMessageClientHandler;
import io.github.lunasaw.gb28181.common.entity.query.DeviceConfigDownload;
import io.github.lunasaw.gb28181.common.entity.query.PresetQuery;
import io.github.lunasaw.gb28181.common.entity.query.PTZPositionQuery;
import io.github.lunasaw.gb28181.common.entity.query.MobilePositionQuery;
import io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify;
import io.github.lunasaw.gb28181.common.entity.response.PTZPositionResponse;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.PtzPositionQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.DeviceMobileQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.PtzPositionMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.notify.MobilePositionNotifyMessageHandler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeQueryExchange.Kind;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigDownloadResponse;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigResponse;
import io.github.lunasaw.gb28181.common.entity.response.PresetQueryResponse;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.CatalogQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.ConfigDownloadMessageHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.PresetQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerLifecycleEvent;
import io.github.lunasaw.gbproxy.server.api.ingress.GbRegistrationSession;
import io.github.lunasaw.gbproxy.server.api.dto.LifecycleType;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.context.event.EventListener;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.ConfigDownloadResponseMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.response.PresetQueryResponseMessageHandler;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sip.common.transmit.event.message.MessageHandler;
import io.github.lunasaw.sip.common.transmit.event.request.SipRequestProcessorAbstract;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeChannelManager;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import javax.sip.RequestEvent;
import lombok.RequiredArgsConstructor;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/** Missing, false and unrecognized values retain the original SDK handlers. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("${sip.client.enabled:false}")
@ConditionalOnProperty(name = "voglander.cascade.query-details-enabled", havingValue = "true")
@RequiredArgsConstructor
class CascadeQueryDetails {
    private final CascadePlatformManager platforms;
    private final CascadeChannelManager bindings;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final CascadeInviteAuthorization authorization;
    private final CascadeQueryExchange exchange;
    private final ConcurrentHashMap<String, Connection> tcp = new ConcurrentHashMap<>();

    private record Connection(String ip, Integer port, long deadline, GbRegistrationSession session) {
        boolean live() {
            return deadline - System.nanoTime() > 0 && (session == null || session.isCurrent());
        }
    }

    @EventListener
    public void onConnection(ServerLifecycleEvent event) {
        var id = event.getDeviceId();
        if (id == null) return;
        if (event.getType() == LifecycleType.OFFLINE) {
            tcp.computeIfPresent(id, (key, link) -> link.session() == null || !link.live() ? null : link);
            return;
        }
        var info = event.getRegisterInfo();
        if (event.getType() != LifecycleType.REGISTER || info == null) return;
        if (!"TCP".equalsIgnoreCase(info.getTransport()) || info.getExpire() == null || info.getExpire() <= 0) {
            tcp.remove(id);
            return;
        }
        var current = new Connection(info.getRemoteIp(), info.getRemotePort(),
            System.nanoTime() + TimeUnit.SECONDS.toNanos(info.getExpire()), event.getSession());
        if (current.live()) tcp.put(id, current);
    }

    // 持久化的 TCP 临时源端口不代表本次启动时仍有连接。未经本次 REGISTER，不发起反向连接。
    boolean connected(String id) {
        var device = devices.getByDeviceId(id);
        if (device == null) return false;
        if (device.getExtendInfo() == null || !"TCP".equalsIgnoreCase(device.getExtendInfo().getTransport())) return true;
        var current = tcp.get(id);
        if (current == null) return false;
        if (!current.live()) {
            tcp.remove(id, current);
            return false;
        }
        return java.util.Objects.equals(device.getIp(), current.ip()) && java.util.Objects.equals(device.getPort(), current.port());
    }

    @Bean
    static CascadeQueryExchange cascadeQueryExchange(ObjectProvider<DeviceSessionCache> sessions,
        ObjectProvider<CommandStrategyFactory> commands, ObjectProvider<ServerDeviceSupplier> supplier) {
        return new CascadeQueryExchange(sessions, commands, supplier);
    }

    // QueryListener receives only the From ID. Check the actual SIP peer before the SDK drops that context.
    @Bean
    static BeanPostProcessor queryMessagePeers(ObjectProvider<CascadeQueryDetails> details) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                boolean reply = bean instanceof PresetQueryResponseMessageHandler
                    || bean.getClass() == PtzPositionMessageHandler.class || bean.getClass() == MobilePositionNotifyMessageHandler.class
                    || bean.getClass() == HomePositionMessageHandler.class || bean.getClass() == SdCardStatusMessageHandler.class
                    || bean.getClass() == CruiseTrackListMessageHandler.class || bean.getClass() == CruiseTrackMessageHandler.class
                    || bean instanceof ConfigDownloadResponseMessageHandler;
                if (!reply && !(bean instanceof CatalogQueryMessageClientHandler)
                    && !(bean instanceof PtzPositionQueryMessageClientHandler) && !(bean instanceof DeviceMobileQueryMessageClientHandler)
                    && !(bean instanceof HomePositionQueryMessageClientHandler) && !(bean instanceof SdCardStatusQueryMessageClientHandler)
                    && !(bean instanceof CruiseTrackListQueryMessageClientHandler) && !(bean instanceof CruiseTrackQueryMessageClientHandler)
                    && !(bean instanceof PresetQueryMessageClientHandler) && !(bean instanceof ConfigDownloadMessageHandler)) {
                    return bean;
                }
                var proxy = new ProxyFactory(bean);
                proxy.setProxyTargetClass(true);
                proxy.addAdvice((MethodInterceptor) call -> {
                    if (!"handleWithXml".equals(call.getMethod().getName())) return call.proceed();
                    if (!(call.getArguments()[0] instanceof RequestEvent event)
                        || !(event.getRequest() instanceof SIPRequest request)) return null;
                    var route = details.getObject();
                    if (reply) return route.exchange.receive(request, call);
                    return route.permitted(request) ? call.proceed() : null;
                });
                var handler = (MessageHandler) proxy.getProxy();
                SipRequestProcessorAbstract.addHandler(handler);
                return handler;
            }
        };
    }

    private boolean permitted(SIPRequest request) {
        if (!authorization.verifiedUpper(request)) return false;
        var platform = upper(SipUtils.getUserIdFromFromHeader(request));
        // The SDK's client supplier resolves a local device before a same-ID upper. Never reply to that device.
        if (platform == null || devices.getByDeviceId(platform.getPlatformId()) != null) return false;
        String to = SipUtils.getUserIdFromToHeader(request);
        return StringUtils.hasText(to) && (to.equals(platform.getLocalClientId())
            || authorization.allowedChannel(request) != null);
    }

    CascadePlatformDTO upper(String id) {
        if (!StringUtils.hasText(id)) return null;
        var upper = platforms.getByPlatformId(id);
        return CascadePlatformManager.isActiveUpper(upper) && id.equals(upper.getPlatformId()) ? upper : null;
    }

    boolean self(CascadePlatformDTO upper, String id) {
        return StringUtils.hasText(id) && (id.equals(upper.getPlatformId()) || id.equals(upper.getLocalClientId()));
    }

    private record Target(Long bindingId, Long deviceKey, Long channelKey, String device, String channel,
                          DeviceAgreementEnum type, boolean online) {}

    private Target resolve(String platform, CascadeChannelDTO row) {
        if (row == null || !platform.equals(row.getPlatformId()) || !Integer.valueOf(1).equals(row.getEnabled())
            || !StringUtils.hasText(row.getLocalDeviceId()) || !StringUtils.hasText(row.getLocalChannelId())
            || !StringUtils.hasText(row.getCascadeChannelId())) return null;
        var type = bindings.forwardingTarget(row);
        if (type == null) return null;
        var device = devices.getByDeviceId(row.getLocalDeviceId());
        var channel = channels.getDtoByDeviceId(row.getLocalDeviceId(), row.getLocalChannelId());
        if (device == null || !row.getLocalDeviceId().equals(device.getDeviceId())
            || !type.getType().equals(device.getType())) return null;
        // An authorized device-level mapping may have no separate row for its own channel.
        if (channel == null) {
            if (!row.getLocalChannelId().equals(device.getDeviceId())) return null;
            return new Target(row.getId(), device.getId(), null, device.getDeviceId(), row.getLocalChannelId(), type,
                Integer.valueOf(1).equals(device.getStatus()));
        }
        if (!row.getLocalDeviceId().equals(channel.getDeviceId())
            || !row.getLocalChannelId().equals(channel.getChannelId())) return null;
        return new Target(row.getId(), device.getId(), channel.getId(), device.getDeviceId(), channel.getChannelId(), type,
            Integer.valueOf(1).equals(device.getStatus()) && Integer.valueOf(1).equals(channel.getStatus()));
    }

    String status(String platform, CascadeChannelDTO row) {
        var target = resolve(platform, row);
        if (target == null) return null;
        return target.online() ? "ON" : "OFF";
    }

    private Target current(String platform, String alias) {
        if (!StringUtils.hasText(alias)) return null;
        var row = bindings.getByPlatformAndCascadeChannelId(platform, alias);
        return row != null && alias.equals(row.getCascadeChannelId()) ? resolve(platform, row) : null;
    }

    boolean ownsAlarm(String platform, String device, String channel, String alias) {
        var target = current(platform, alias);
        return target != null && target.device().equals(device) && target.channel().equals(channel);
    }

    private Object query(CascadePlatformDTO peer, String alias, Kind kind, CascadeQueryExchange.Body message) {
        if (peer == null) return null;
        String platform = peer.getPlatformId();
        var target = current(platform, alias);
        if (target == null || !target.online() || (target.type() != DeviceAgreementEnum.GB28181_IPC
            && target.type() != DeviceAgreementEnum.GB28181_NVR)) return null;
        if (!connected(target.device())) return null;
        var reply = exchange.query(target.device(), target.channel(), kind, message);
        // No transaction or lock spans the lower device's round trip.
        return reply != null && peer.equals(upper(platform)) && target.equals(current(platform, alias)) ? reply : null;
    }

    HomePositionResponse home(CascadePlatformDTO peer, HomePositionQuery request) {
        if (!StringUtils.hasText(request.getSn()) || !(query(peer, request.getDeviceId(), Kind.HOME,
            (sn, channel) -> new HomePositionQuery(Kind.HOME.command, sn, channel)) instanceof HomePositionResponse lower)) return null;
        var value = lower.getHomePosition();
        if (value != null && (!between(value.getEnabled(), 0, 1)
            || (value.getPresetIndex() != null && !between(value.getPresetIndex(), 0, 255))
            || (value.getResetTime() != null && value.getResetTime() < 0))) return null;
        var reply = new HomePositionResponse(request.getSn(), request.getDeviceId());
        reply.setHomePosition(value);
        return reply;
    }

    CruiseTrackListResponse tracks(CascadePlatformDTO peer, CruiseTrackListQuery request) {
        if (!StringUtils.hasText(request.getSn()) || !(query(peer, request.getDeviceId(), Kind.TRACKS,
            (sn, channel) -> new CruiseTrackListQuery(Kind.TRACKS.command, sn, channel)) instanceof CruiseTrackListResponse lower)) return null;
        var list = lower.getCruiseTrackList();
        var rows = complete(lower.getSumNum(), list == null ? Integer.valueOf(0) : list.getNum(), list == null ? null : list.getTracks());
        if (rows == null || rows.stream().anyMatch(row -> row == null || !between(row.getNumber(), 0, 255))) return null;
        var reply = new CruiseTrackListResponse(request.getSn(), request.getDeviceId());
        reply.setSumNum(rows.size());
        reply.setCruiseTrackList(new CruiseTrackListResponse.CruiseTrackList(rows.size(), rows));
        return reply;
    }

    CruiseTrackResponse track(CascadePlatformDTO peer, CruiseTrackQuery request) {
        Integer number = request.getNumber();
        if (!StringUtils.hasText(request.getSn()) || !between(number, 0, 255)
            || !(query(peer, request.getDeviceId(), Kind.TRACK, (sn, channel) -> {
                var track = new CruiseTrackQuery(Kind.TRACK.command, sn, channel);
                track.setNumber(number);
                return track;
            }) instanceof CruiseTrackResponse lower) || !number.equals(lower.getNumber())) return null;
        var list = lower.getCruisePointList();
        var rows = complete(lower.getSumNum(), list == null ? Integer.valueOf(0) : list.getNum(), list == null ? null : list.getPoints());
        if (rows == null || rows.stream().anyMatch(point -> point == null || !between(point.getPresetIndex(), 0, 255)
            || point.getStayTime() == null || point.getStayTime() < 0 || !between(point.getSpeed(), 1, 15))) return null;
        var reply = new CruiseTrackResponse(request.getSn(), request.getDeviceId());
        reply.setNumber(number);
        reply.setName(lower.getName());
        reply.setSumNum(rows.size());
        reply.setCruisePointList(new CruiseTrackResponse.CruisePointList(rows.size(), rows));
        return reply;
    }

    SDCardStatusResponse card(CascadePlatformDTO peer, SDCardStatusQuery request) {
        if (!StringUtils.hasText(request.getSn()) || !(query(peer, request.getDeviceId(), Kind.CARD,
            (sn, channel) -> new SDCardStatusQuery(Kind.CARD.command, sn, channel)) instanceof SDCardStatusResponse lower)) return null;
        var list = lower.getSdCardStatusInfo();
        var rows = complete(lower.getSumNum(), list == null ? Integer.valueOf(0) : list.getNum(), list == null ? null : list.getItems());
        if (rows == null || rows.size() > 8 || rows.stream().anyMatch(item -> item == null || item.getId() == null
            || !StringUtils.hasText(item.getHddName()) || !StringUtils.hasText(item.getStatus())
            || item.getCapacity() == null || item.getFreeSpace() == null
            || !between(item.getFreeSpace(), 0, item.getCapacity())
            || (item.getFormatProgress() != null && !between(item.getFormatProgress(), 0, 100)))) return null;
        var reply = new SDCardStatusResponse(request.getSn(), request.getDeviceId());
        reply.setSumNum(rows.size());
        reply.setSdCardStatusInfo(new SDCardStatusResponse.SDCardStatusInfo(rows.size(), rows));
        return reply;
    }

    private static boolean between(Integer value, int min, int max) {
        return value != null && value >= min && value <= max;
    }

    // GB/T 28181 A.2.6.13–16 permits an absent list when SumNum is zero. Never report a partial page as a full list.
    private static <T> java.util.List<T> complete(Integer total, Integer num, java.util.List<T> items) {
        if (num == null || !num.equals(total)) return null;
        if (items == null && num == 0) return java.util.List.of();
        return items != null && items.size() == num ? items : null;
    }

    PTZPositionResponse ptz(CascadePlatformDTO peer, PTZPositionQuery request) {
        if (peer == null || !StringUtils.hasText(request.getSn())
            || !(query(peer, request.getDeviceId(), Kind.PTZ,
                (sn, channel) -> new PTZPositionQuery(Kind.PTZ.command, sn, channel)) instanceof PTZPositionResponse lower)
            || lower.getPan() == null || lower.getTilt() == null || lower.getZoom() == null
            || !Double.isFinite(lower.getPan()) || !Double.isFinite(lower.getTilt()) || !Double.isFinite(lower.getZoom())) return null;
        var reply = new PTZPositionResponse(request.getSn(), request.getDeviceId());
        reply.setPan(lower.getPan());
        reply.setTilt(lower.getTilt());
        reply.setZoom(lower.getZoom());
        reply.setHorizontalFieldAngle(lower.getHorizontalFieldAngle());
        reply.setVerticalFieldAngle(lower.getVerticalFieldAngle());
        reply.setMaxViewDistance(lower.getMaxViewDistance());
        return reply;
    }

    MobilePositionNotify mobile(CascadePlatformDTO peer, MobilePositionQuery request) {
        if (peer == null || !StringUtils.hasText(request.getSn())
            || !(query(peer, request.getDeviceId(), Kind.MOBILE,
                (sn, channel) -> new MobilePositionQuery(sn, channel, null)) instanceof MobilePositionNotify lower)
            || !StringUtils.hasText(lower.getTime()) || lower.getLatitude() == null || lower.getLongitude() == null
            || !Double.isFinite(lower.getLatitude()) || !Double.isFinite(lower.getLongitude())) return null;
        var reply = new MobilePositionNotify("MobilePosition", request.getSn(), request.getDeviceId());
        reply.setTime(lower.getTime());
        reply.setLongitude(lower.getLongitude());
        reply.setLatitude(lower.getLatitude());
        reply.setSpeed(lower.getSpeed());
        reply.setDirection(lower.getDirection());
        reply.setAltitude(lower.getAltitude());
        return reply;
    }

    PresetQueryResponse presets(CascadePlatformDTO peer, PresetQuery request) {
        if (!StringUtils.hasText(request.getSn())
            || !(query(peer, request.getDeviceId(), Kind.PRESETS, PresetQuery::new) instanceof PresetQueryResponse response)) return null;
        var list = response.getPresetList();
        if (list == null || list.getNum() == null) return null;
        var items = list.getItems();
        if (items == null && list.getNum() == 0) items = java.util.List.of();
        if (items == null || list.getNum() != items.size()
            || items.stream().anyMatch(item -> item == null || !StringUtils.hasText(item.getPresetId()))) return null;
        return new PresetQueryResponse(request.getSn(), request.getDeviceId(),
            new PresetQueryResponse.PresetList(items.size(), items));
    }

    DeviceConfigResponse config(CascadePlatformDTO peer, DeviceConfigDownload request) {
        var reply = download(peer, request);
        return reply == null ? null : new DeviceConfigResponse(request.getSn(), request.getDeviceId(), reply.getResult());
    }

    DeviceConfigDownloadResponse download(CascadePlatformDTO peer, DeviceConfigDownload request) {
        if (!StringUtils.hasText(request.getSn()) || !StringUtils.hasText(request.getConfigType())
            || !(query(peer, request.getDeviceId(), Kind.CONFIG, (sn, channel) -> {
                var config = new DeviceConfigDownload(Kind.CONFIG.command, sn, channel);
                config.setConfigType(request.getConfigType());
                return config;
            }) instanceof DeviceConfigDownloadResponse reply)
            || !("OK".equals(reply.getResult()) || "ERROR".equals(reply.getResult()))) return null;
        // 仅投影所查的参数；下级标识、名称和未请求的其他配置不向上透传。
        var result = new DeviceConfigDownloadResponse();
        result.setSn(request.getSn());
        result.setDeviceId(request.getDeviceId());
        result.setResult(reply.getResult());
        if ("OK".equals(reply.getResult())) {
            switch (request.getConfigType()) {
                case "BasicParam" -> {
                    var basic = reply.getBasicParam();
                    if (basic != null) result.setBasicParam(new DeviceConfigDownloadResponse.BasicParamConfig(
                        request.getDeviceId(), basic.getExpiration(), basic.getHeartBeatInterval(), basic.getHeartBeatCount()));
                }
                case "VideoParamOpt" -> result.setVideoParamOpt(reply.getVideoParamOpt());
                case "VideoParamAttribute" -> result.setVideoParamAttribute(reply.getVideoParamAttribute());
                case "AudioParam" -> result.setAudioParam(reply.getAudioParam());
                default -> result.setResult("ERROR");
            }
        }
        return result;
    }
}
