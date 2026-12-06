package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gbproxy.server.transmit.request.message.MessageServerHandlerAbstract;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import javax.sip.RequestEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** Registered on the server only so Sip-Proxy still owns the empty transaction acknowledgement. */
@Component
@ConditionalOnProperty(name = "sip.server.enabled", havingValue = "true")
class CascadeGuardResponseHandler extends MessageServerHandlerAbstract {
    private final CascadeChannelGuard guard;

    CascadeGuardResponseHandler(ApplicationEventPublisher publisher, ServerDeviceSupplier supplier, CascadeChannelGuard guard) {
        super(publisher, supplier);
        this.guard = guard;
    }

    @Override public String getCmdType() { return "DeviceControl"; }
    @Override public String getRootType() { return "Response"; }

    @Override public void handForEvt(RequestEvent event) {
        if (!(event.getRequest() instanceof SIPRequest request)) return;
        var body = CascadePtzControlObserver.elements(request.getRawContent(), "Response");
        guard.accept(request, body.get("DeviceID"), body.get("SN"), body.get("Result"));
    }
}
