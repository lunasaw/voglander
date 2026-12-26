package io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import io.github.lunasaw.sipgateway.core.api.BusinessNotifier;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayEvent;
import io.github.lunasaw.voglander.manager.event.ShardDispatcher;

/**
 * GB28181 网关业务回调，sip-gateway 1.8.0 接入业务层的唯一入口。
 *
 * <p>
 * Phase 4 后本类仅做<strong>轻量翻译</strong>：把 {@link GatewayEvent} 翻译为 {@link DeviceEvent}，
 * 提交到 {@link ShardDispatcher} 分片路由，<strong>立即归还 SIP 线程</strong>。
 * 重活（payload 反序列化、业务逻辑、DB 写）全在分片槽单线程中执行。
 * </p>
 *
 * <p>
 * 灰度开关：{@code voglander.event.shard.enabled=false} 时回退旧路径（直接调 dispatcher.dispatch）。
 * </p>
 *
 * @author luna
 * @since 2025-05-29
 */
@Component
@ConditionalOnProperty(name = "voglander.event.shard.enabled", havingValue = "true", matchIfMissing = true)
public class VoglanderBusinessNotifier implements BusinessNotifier {

    @Autowired
    private ShardDispatcher shardDispatcher;

    @Override
    @Async("sipNotifierExecutor")
    public void notify(GatewayEvent event) {
        GbInboundTranslation.forwardTraced(event, null, shardDispatcher::dispatch);
    }

    @Override
    @Async("sipNotifierExecutor")
    public void notify(GatewayEvent event, Object context) {
        GbInboundTranslation.forwardTraced(event, context, shardDispatcher::dispatch);
    }
}
