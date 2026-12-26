package io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier;

import java.util.function.Consumer;

import io.github.lunasaw.gbproxy.server.api.ingress.GbAlarmReceipt;
import io.github.lunasaw.gbproxy.server.api.ingress.GbRegistrationSession;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayEvent;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler.GbRegistrationBindings;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.trace.SipMessageTracer;
import lombok.extern.slf4j.Slf4j;

/** Both ingress paths preserve the legacy payload and keep the SDK evidence out of that payload. */
@Slf4j
final class GbInboundTranslation {
    private GbInboundTranslation() {}

    static void forward(GatewayEvent event, Object context, Consumer<DeviceEvent> dispatcher) {
        // Direct fallback historically dispatches without adding a protocol trace.
        forward(event, context, dispatcher, false);
    }

    static void forwardTraced(GatewayEvent event, Object context, Consumer<DeviceEvent> dispatcher) {
        forward(event, context, dispatcher, true);
    }

    private static void forward(GatewayEvent event, Object context, Consumer<DeviceEvent> dispatcher,
                                boolean trace) {
        if (event == null || event.type() == null) {
            log.warn("Empty gateway event");
            return;
        }
        String[] segments = event.type().split("\\.", 3);
        if (segments.length != 3) {
            log.warn("Invalid gateway event type");
            return;
        }
        try {
            if (trace) {
                SipMessageTracer.recv(event.type(), event.deviceId(), event.correlationId(), event.nodeId(), event.payload());
            }
            DeviceEvent.Ingress ingress = null;
            if (context instanceof GbRegistrationSession session) {
                ingress = new GbRegistrationBindings.Registration(session);
            } else if (context instanceof GbAlarmReceipt receipt) {
                ingress = new GbRegistrationBindings.Alarm(receipt);
            }
            dispatcher.accept(new DeviceEvent(segments[0], segments[1], segments[2], event.deviceId(),
                event.correlationId(), event.timestampMs(), event.payload(), event.nodeId(), ingress));
        } catch (RuntimeException failure) {
            log.error("device_event_delivery protocol=SIP stage=dispatch outcome=exception type={}",
                failure.getClass().getSimpleName());
        }
    }
}
