package io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import io.github.lunasaw.sipgateway.core.api.BusinessNotifier;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayEvent;
import io.github.lunasaw.voglander.manager.event.InboundEventDispatcher;

/**
 * GB28181 网关业务回调（Phase 3 回退版本）。
 * <p>
 * 当 {@code voglander.event.shard.enabled=false} 时激活，直接调用 {@link InboundEventDispatcher}，
 * 不经过分片。用于灰度回退或单机小流量场景。
 * </p>
 *
 * @author luna
 */
@Component
@ConditionalOnProperty(name = "voglander.event.shard.enabled", havingValue = "false")
public class VoglanderBusinessNotifierFallback implements BusinessNotifier {

    @Autowired
    private InboundEventDispatcher dispatcher;

    @Override
    @Async("sipNotifierExecutor")
    public void notify(GatewayEvent event) {
        GbInboundTranslation.forward(event, null, dispatcher::dispatch);
    }

    @Override
    @Async("sipNotifierExecutor")
    public void notify(GatewayEvent event, Object context) {
        GbInboundTranslation.forward(event, context, dispatcher::dispatch);
    }
}
