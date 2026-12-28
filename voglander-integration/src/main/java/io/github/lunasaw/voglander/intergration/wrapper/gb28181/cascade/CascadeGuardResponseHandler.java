package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.gbproxy.server.transmit.event.ServerControlResultEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 复用 SDK 对 Response/DeviceControl 的唯一处理器，不竞争消息路由或重复应答。 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sip.server.enabled", havingValue = "true")
class CascadeGuardResponseHandler {
    private final CascadeChannelGuard guard;

    @EventListener
    public void onResult(ServerControlResultEvent event) {
        guard.accept(event);
    }
}
