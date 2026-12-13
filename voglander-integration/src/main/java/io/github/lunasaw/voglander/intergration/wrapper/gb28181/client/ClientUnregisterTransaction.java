package io.github.lunasaw.voglander.intergration.wrapper.gb28181.client;

import javax.sip.message.Request;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;

import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gbproxy.client.transmit.cmd.strategy.impl.RegisterCommandStrategy;
import io.github.lunasaw.sip.common.context.SipTransactionContext;
import io.github.lunasaw.sip.common.transmit.SipMessageTransmitter;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

/**
 * sip-gateway 1.8.10 reads Expires from the original client transaction on a 401.
 * A stateless unregister has no transaction and is retried as a 3600-second registration.
 * Keep a transaction for the initial unregister only. The SDK still builds both REGISTERs,
 * authenticates the retry and dispatches the result. Ordinary renewals keep their existing timers.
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
            Integer expires = context.getExtra("expires", Integer.class);
            if (expires == null || expires != 0) {
                return super.doSend(context);
            }

            var from = context.getFromDevice();
            var to = context.getToDevice();
            // Preserve the same correlation order as SipSender.SipRequestBuilder.
            String callId = StringUtils.firstNonBlank(SipTransactionContext.getCurrentCallId(), to.getCallId());
            if (callId == null) {
                callId = SipRequestUtils.getNewCallId();
            }
            Request request = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, callId);
            SipMessageTransmitter.setupEventSubscriptions(request, context.getErrorEvent(), context.getOkEvent());
            SipMessageTransmitter.transmitStateful(from.getIp(), request);
            return callId;
        }
    }
}
