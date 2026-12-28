package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ptz.VoglanderServerPtzCommand;
import io.github.lunasaw.sip.common.transmit.event.request.SipRequestProcessorAbstract;
import io.github.lunasaw.sip.common.utils.SipUtils;
import jakarta.annotation.PreDestroy;
import io.github.lunasaw.sip.common.transmit.SipSender;
import io.github.lunasaw.sip.common.utils.XmlUtils;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import javax.sip.TransactionState;
import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import javax.sip.message.Request;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.xml.sax.helpers.DefaultHandler;

/** Handles verified cascade PTZ for both native GB and ONVIF routes. The SDK owns the SIP ACK; this observer never replies to the transaction. */
@Component
@Slf4j
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sip.client.enabled", havingValue = "true")
class CascadePtzControlObserver extends SipRequestProcessorAbstract {
    private static final String method = Request.MESSAGE;
    private final CascadeInviteAuthorization authorization;
    private final CascadeOnvifPtz ptz;
    private final VoglanderServerPtzCommand nativePtz;
    private final CascadePlatformManager platforms;
    private final CascadeDeviceSupplier supplier;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CascadeNotifyPublisher notifications;
    private final ThreadPoolExecutor commands = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(16), task -> new Thread(task, "cascade-onvif-control"));

    @Override public void process(RequestEvent event) { process(event, event.getServerTransaction()); }

    @Override public void process(RequestEvent event, ServerTransaction transaction) {
        if (transaction == null || !(event.getRequest() instanceof SIPRequest request)
            || !method.equals(request.getMethod())) return;
        var upper = platforms.getByPlatformId(SipUtils.getUserIdFromFromHeader(request));
        if (upper == null || !authorization.permitsMessage(request, upper)) return;
        Map<String, String> control = elements(request.getRawContent(), "Control");
        if (!"DeviceControl".equals(control.get("CmdType"))) return;
        String target = control.get("DeviceID");
        if (target == null || !target.matches("[0-9]{20}")) return;
        var binding = authorization.allowedChannel(request, target);
        if (binding == null) return;
        String hex = control.get("PTZCmd");
        var protocol = authorization.forwardingTarget(binding);
        if (protocol == null) return;
        boolean onvif = protocol == DeviceAgreementEnum.ONVIF_IPC;
        if (hex == null) {
            String action = control.get("GuardCmd");
            String sn = control.get("SN");
            if (onvif && ("SetGuard".equals(action) || "ResetGuard".equals(action))
                && sn != null && sn.matches("[0-9]{1,10}")) {
                try {
                    commands.execute(() -> rejectUnsupportedGuard(request, transaction, target, sn, binding.getLocalDeviceId()));
                } catch (RejectedExecutionException e) {
                    log.warn("Cascade Guard queue unavailable, channel={}", target);
                }
            }
            return;
        }
        try {
            if (!hex.matches("[a-fA-F0-9]{16}") || !PTZInstructionFormat.fromHexString(hex).isValid())
                throw new IllegalArgumentException("Invalid PTZ command");
            var motion = onvif ? CascadeOnvifPtz.Motion.parse(hex) : null;
            commands.execute(() -> {
                var current = authorization.allowedChannel(request, target);
                if (current == null || !binding.getLocalDeviceId().equals(current.getLocalDeviceId())
                    || !java.util.Objects.equals(binding.getLocalChannelId(), current.getLocalChannelId())) return;
                try {
                    if (authorization.forwardingTarget(current) != protocol) return;
                    if (onvif) {
                        ptz.execute(current, motion);
                        log.info("ONVIF cascade PTZ device confirmed, channel={}, stop={}", target, motion.stop());
                    } else {
                        var result = current.getLocalChannelId() == null || current.getLocalChannelId().equals(current.getLocalDeviceId())
                            ? nativePtz.controlDevicePtz(current.getLocalDeviceId(), hex)
                            : nativePtz.controlChannelPtz(current.getLocalDeviceId(), current.getLocalChannelId(), hex);
                        if (!result.isSuccess()) log.warn("Native cascade PTZ not submitted, channel={}", target);
                        else if (notifications != null && "00".equals(hex.substring(6, 8))) {
                            notifications.pushPtz(upper.getPlatformId(), target);
                        }
                    }
                } catch (RuntimeException e) {
                    log.warn("Cascade PTZ did not complete, channel={}, failure={}", target, e.getClass().getSimpleName());
                }
            });
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            log.info("Cascade PTZ not translated, channel={}", target);
        } catch (RejectedExecutionException e) {
            log.warn("Cascade PTZ queue unavailable, channel={}", target);
        }
    }

    private void rejectUnsupportedGuard(SIPRequest request, ServerTransaction transaction, String alias, String sn, String local) {
        try {
            for (int i = 0; i < 20 && transaction.getState() != TransactionState.COMPLETED; i++) Thread.sleep(10);
            if (transaction.getState() != TransactionState.COMPLETED) return;
            var channel = authorization.allowedChannel(request, alias);
            var platform = platforms.getByPlatformId(SipUtils.getUserIdFromFromHeader(request));
            if (channel == null || !local.equals(channel.getLocalDeviceId()) || platform == null
                || authorization.forwardingTarget(channel) != DeviceAgreementEnum.ONVIF_IPC) return;
            var peer = supplier.buildToDevice(platform);
            if (!"UDP".equalsIgnoreCase(peer.getTransport())) return;
            var error = new CascadeGuardResult(sn, alias, "ERROR");
            SipSender.doMessageRequest(supplier.buildFromDevice(platform), peer, XmlUtils.toString("UTF-8", error), null, null);
            log.info("ONVIF Guard unsupported, negative GB business response submitted, channel={}, sn={}", alias, sn);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.warn("Could not submit ONVIF Guard business result, channel={}, failure={}", alias, e.getClass().getSimpleName());
        }
    }

    static Map<String, String> elements(byte[] payload, String rootName) {
        if (payload == null || payload.length == 0 || payload.length > 8192) return Map.of();
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler());
            var root = builder.parse(new ByteArrayInputStream(payload)).getDocumentElement();
            if (!rootName.equals(root.getTagName())) return Map.of();
            var values = new java.util.HashMap<String, String>();
            for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element element
                    && values.putIfAbsent(element.getTagName(), element.getTextContent().strip()) != null)
                    return Map.of();
            }
            return values;
        } catch (Exception e) {
            return Map.of();
        }
    }

    @PreDestroy void shutdown() { commands.shutdownNow(); }
}
