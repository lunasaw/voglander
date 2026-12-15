package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.control.DeviceControlMessageHandler;
import io.github.lunasaw.gbproxy.client.transmit.request.message.handler.query.RecordInfoQueryMessageClientHandler;
import io.github.lunasaw.sip.common.transmit.event.message.MessageHandler;
import io.github.lunasaw.sip.common.transmit.event.request.SipRequestProcessorAbstract;
import javax.sip.RequestEvent;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class CascadeDeviceMessageAuthorization {

    @Bean
    static BeanPostProcessor cascadePeerMessageHandlers(ObjectProvider<CascadeInviteAuthorization> authorization) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (!(bean instanceof RecordInfoQueryMessageClientHandler)
                    && !(bean instanceof DeviceControlMessageHandler)) return bean;
                var proxy = new ProxyFactory(bean);
                proxy.setProxyTargetClass(true);
                proxy.addAdvice((MethodInterceptor) invocation -> {
                    if ("handleWithXml".equals(invocation.getMethod().getName())
                        && invocation.getArguments()[0] instanceof RequestEvent event
                        && event.getRequest() instanceof SIPRequest request) {
                        var guard = authorization.getObject();
                        if (guard.knownUpper(request) && !guard.verifiedUpper(request)) return null;
                    }
                    return invocation.proceed();
                });
                var guarded = (MessageHandler) proxy.getProxy();
                // The SDK registered the original handler during initialization. Keep its parsing and SIP ACK.
                SipRequestProcessorAbstract.addHandler(guarded);
                return guarded;
            }
        };
    }
}
