package io.github.lunasaw.voglander.intergration.wrapper.gb28181.client;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;

import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gbproxy.client.transmit.cmd.strategy.impl.RegisterCommandStrategy;

/**
 * The pinned sip-common already keeps the original REGISTER transaction and
 * Expires header across the authentication challenge. Keep this compatibility
 * post-processor so older bean wiring remains valid, while delegating to the
 * SDK strategy instead of rebuilding an unauthenticated request locally.
 */
@Component
final class ClientUnregisterTransaction implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
        if ("clientRegisterCommandStrategy".equals(name) && bean.getClass() == RegisterCommandStrategy.class) {
            return new TransactionalUnregister();
        }
        return bean;
    }

    private static final class TransactionalUnregister extends RegisterCommandStrategy {
        @Override
        protected String doSend(CommandContext context) {
            return super.doSend(context);
        }
    }
}
