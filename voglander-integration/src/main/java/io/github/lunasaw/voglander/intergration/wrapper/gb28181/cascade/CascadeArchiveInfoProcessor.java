package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.mansrtsp.ManSrtspParser;
import io.github.lunasaw.gbproxy.client.transmit.request.info.InfoRequestProcessor;
import io.github.lunasaw.gbproxy.server.transmit.request.info.ServerInfoRequestProcessor;
import io.github.lunasaw.sip.common.utils.SipUtils;
import io.github.lunasaw.gbproxy.server.enums.PlayActionEnums;
import io.github.lunasaw.sip.common.transmit.ResponseCmd;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ArchiveInfoTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.charset.StandardCharsets;
import javax.sip.DialogState;
import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import javax.sip.header.ContentTypeHeader;
import javax.sip.message.Request;

/** Extend the client INFO path only for configured cascade peers; do not ACK before the device's reply. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sip.client.enabled", havingValue = "true")
public class CascadeArchiveInfoProcessor {
    @Bean
    static BeanPostProcessor cascadeInfoProcessor(ObjectProvider<CascadeMediaInviteListener> sessions,
        ObjectProvider<CascadeInviteAuthorization> acl, ObjectProvider<ArchiveInfoTransport> transport) {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean, String name) {
                if ("clientInfoRequestProcessor".equals(name) && bean instanceof InfoRequestProcessor original) {
                    return new Overlay(original, sessions, acl, transport);
                }
                if ("serverInfoRequestProcessor".equals(name) && bean instanceof ServerInfoRequestProcessor original) {
                    return new ServerOverlay(original, acl);
                }
                return bean;
            }
        };
    }

    static final class ServerOverlay extends ServerInfoRequestProcessor {
        @SuppressWarnings("unused")
        private final String method = Request.INFO;
        private final ServerInfoRequestProcessor original;
        private final ObjectProvider<CascadeInviteAuthorization> acl;

        ServerOverlay(ServerInfoRequestProcessor original, ObjectProvider<CascadeInviteAuthorization> acl) {
            this.original = original;
            this.acl = acl;
        }

        @Override public void process(RequestEvent event) { process(event, event.getServerTransaction()); }

        @Override public void process(RequestEvent event, ServerTransaction transaction) {
            // The stock server INFO bean otherwise sends an immediate 200 on the same shared listener.
            if (event.getRequest() instanceof SIPRequest request && acl.getObject().knownUpper(request)) return;
            original.process(event, transaction);
        }
    }

    static final class Overlay extends InfoRequestProcessor {
        // SIP auto-config looks up this field on the concrete processor class.
        @SuppressWarnings("unused")
        private final String method = Request.INFO;
        private final InfoRequestProcessor original;
        private final ObjectProvider<CascadeMediaInviteListener> sessions;
        private final ObjectProvider<CascadeInviteAuthorization> acl;
        private final ObjectProvider<ArchiveInfoTransport> transport;

        Overlay(InfoRequestProcessor original, ObjectProvider<CascadeMediaInviteListener> sessions,
            ObjectProvider<CascadeInviteAuthorization> acl, ObjectProvider<ArchiveInfoTransport> transport) {
            this.original = original;
            this.sessions = sessions;
            this.acl = acl;
            this.transport = transport;
        }

        @Override public void process(RequestEvent event) { process(event, event.getServerTransaction()); }

        @Override public void process(RequestEvent event, ServerTransaction transaction) {
            if (!(event.getRequest() instanceof SIPRequest request) || !acl.getObject().knownUpper(request)) {
                original.process(event, transaction);
                return;
            }
            var dialog = event.getDialog();
            if (request.getCallId() == null || request.getTo() == null || request.getFrom() == null
                || dialog == null || dialog.getState() != DialogState.CONFIRMED
                || !java.util.Objects.equals(dialog.getLocalTag(), request.getTo().getTag())
                || !java.util.Objects.equals(dialog.getRemoteTag(), request.getFrom().getTag())
                || !dialog.getCallId().getCallId().equals(request.getCallId().getCallId())) {
                respond(event, transaction, 481);
                return;
            }
            var bind = acl.getObject().allowedDialogChannel(request);
            if (bind == null) { respond(event, transaction, 403); return; }
            String callId = request.getCallId().getCallId();
            var source = sessions.getObject().archiveForControl(callId, SipUtils.getUserIdFromFromHeader(request), bind);
            if (source == null) { respond(event, transaction, 481); return; }
            if (source.archiveCallId() == null) { respond(event, transaction, 501); return; }
            String body;
            try { body = normalizeBody(request); }
            catch (UnsupportedOperationException e) { respond(event, transaction, 415); return; }
            catch (RuntimeException e) { respond(event, transaction, 400); return; }
            transport.getObject().send(source.archiveCallId(), body, 3).whenComplete((status, error) ->
                respond(event, transaction, error == null ? status : 502));
        }

        private static void respond(RequestEvent event, ServerTransaction transaction, int status) {
            try { ResponseCmd.sendResponse(status, event, transaction); } catch (Exception ignored) { /* dialog already closed */ }
        }
    }

    static String normalizeBody(SIPRequest request) {
        if (!(request.getHeader(ContentTypeHeader.NAME) instanceof ContentTypeHeader type)
            || !"application".equalsIgnoreCase(type.getContentType()) || !"MANSRTSP".equalsIgnoreCase(type.getContentSubType()))
            throw new UnsupportedOperationException();
        byte[] raw = request.getRawContent();
        if (raw == null || raw.length == 0 || raw.length > 2048) throw new IllegalArgumentException();
        var control = ManSrtspParser.parse(new String(raw, StandardCharsets.US_ASCII));
        if (control == null || control.getMethod() == null) throw new IllegalArgumentException();
        if ("PAUSE".equalsIgnoreCase(control.getMethod())) return PlayActionEnums.PLAY_RESUME.getControlBody();
        if (!"PLAY".equalsIgnoreCase(control.getMethod())) throw new IllegalArgumentException();
        if (control.getScale() != null) {
            double scale = control.getScale();
            if (!Double.isFinite(scale) || scale < 0.25 || scale > 8) throw new IllegalArgumentException();
            return PlayActionEnums.PLAY_SPEED.getControlBody(scale);
        }
        String range = control.getRange();
        if (range == null || range.isBlank() || range.replace(" ", "").equalsIgnoreCase("npt=now-"))
            return PlayActionEnums.PLAY_NOW.getControlBody();
        if (!range.matches("(?i)npt=\\d{1,5}-(?:\\d{1,5})?")) throw new IllegalArgumentException();
        Long offset = CascadeMediaInviteListener.parseRangeSeconds(range);
        if (offset == null || offset > 86400) throw new IllegalArgumentException();
        return PlayActionEnums.PLAY_RANGE.getControlBody(offset);
    }
}
