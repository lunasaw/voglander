package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.query.DeviceConfigDownload;
import io.github.lunasaw.gb28181.common.entity.query.PresetQuery;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigDownloadResponse;
import io.github.lunasaw.gb28181.common.entity.response.DeviceConfigResponse;
import io.github.lunasaw.gb28181.common.entity.response.PresetQueryResponse;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandStrategyFactory;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.CatalogQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.ConfigDownloadMessageHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.PresetQueryMessageClientHandler;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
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
@ConditionalOnExpression("${sip.client.enabled:false} and not ${voglander.protocol-lab.enabled:false}")
@ConditionalOnProperty(name = "voglander.cascade.query-details-enabled", havingValue = "true")
@RequiredArgsConstructor
class CascadeQueryDetails {
    private final CascadePlatformManager platforms;
    private final CascadeChannelManager bindings;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final CascadeInviteAuthorization authorization;
    private final CascadeQueryExchange exchange;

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
                    || bean instanceof ConfigDownloadResponseMessageHandler;
                if (!reply && !(bean instanceof CatalogQueryMessageClientHandler)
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

    private Object query(CascadePlatformDTO peer, String alias, String configType) {
        String platform = peer.getPlatformId();
        var target = current(platform, alias);
        if (target == null || !target.online() || (target.type() != DeviceAgreementEnum.GB28181_IPC
            && target.type() != DeviceAgreementEnum.GB28181_NVR)) return null;
        var reply = exchange.query(target.device(), target.channel(), configType);
        // No transaction or lock spans the lower device's round trip.
        return reply != null && peer.equals(upper(platform)) && target.equals(current(platform, alias)) ? reply : null;
    }

    PresetQueryResponse presets(CascadePlatformDTO peer, PresetQuery request) {
        if (!StringUtils.hasText(request.getSn())
            || !(query(peer, request.getDeviceId(), null) instanceof PresetQueryResponse response)) return null;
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
        if (!StringUtils.hasText(request.getSn()) || !StringUtils.hasText(request.getConfigType())
            || !(query(peer, request.getDeviceId(), request.getConfigType()) instanceof DeviceConfigDownloadResponse reply)
            || !("OK".equals(reply.getResult()) || "ERROR".equals(reply.getResult()))) return null;
        // QueryListener 1.8.10 returns only the result envelope, never the lower device's configuration fields.
        return new DeviceConfigResponse(request.getSn(), request.getDeviceId(), reply.getResult());
    }
}
