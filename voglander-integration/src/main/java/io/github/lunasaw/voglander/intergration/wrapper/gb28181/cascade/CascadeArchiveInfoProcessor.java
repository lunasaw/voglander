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
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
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
            if (source.archiveCallId() == null) {
                controlArchive(event, transaction, request, callId, source);
                return;
            }
            String body;
            try { body = normalizeBody(request); }
            catch (UnsupportedOperationException e) { respond(event, transaction, 415); return; }
            catch (RuntimeException e) { respond(event, transaction, 400); return; }
            transport.getObject().send(source.archiveCallId(), body, 3).whenComplete((status, error) -> {
                int code = error == null && status != null ? status : 502;
                respond(event, transaction, code);
                if (code >= 200 && code < 300 && body.startsWith("TEARDOWN ")) {
                    sessions.getObject().finishArchive(callId, source);
                }
            });
        }

        private void controlArchive(RequestEvent event, ServerTransaction transaction, SIPRequest request,
            String callId, CascadeLiveSource.Stream source) {
            if (!(source.release() instanceof ArchiveControl handle)) {
                respond(event, transaction, 501);
                return;
            }
            if (!handle.active()) { respond(event, transaction, 481); return; }
            ArchiveControl.Action command;
            try { command = archiveCommand(request, handle.durationSeconds()); }
            catch (UnsupportedOperationException e) { respond(event, transaction, 415); return; }
            catch (IllegalArgumentException e) { respond(event, transaction, 400); return; }

            CompletionStage<ArchiveControl.Result> reply;
            try { reply = handle.execute(request.getCSeq().getSeqNumber(), command); }
            catch (RuntimeException e) { respond(event, transaction, 502); return; }
            String upper = SipUtils.getUserIdFromFromHeader(request);
            reply.whenComplete((result, error) -> {
                // A late reply cannot confirm a BYE'd or replaced stream on the same Call-ID.
                int status = 502;
                try {
                    if (error == null && result != null) {
                        status = switch (result) {
                            case APPLIED -> confirmedStatus(request, callId, upper, source);
                            case EXPIRED -> 481;
                            case UNSUPPORTED -> 501;
                            case BUSY -> 503;
                            case REJECTED -> 502;
                        };
                    }
                } finally {
                    respond(event, transaction, status);
                }
            });
        }

        private int confirmedStatus(SIPRequest request, String callId, String upper, CascadeLiveSource.Stream source) {
            var current = acl.getObject().allowedDialogChannel(request);
            if (current == null) return 403;
            return sessions.getObject().archiveForControl(callId, upper, current) == source ? 200 : 481;
        }

        private static void respond(RequestEvent event, ServerTransaction transaction, int status) {
            try { ResponseCmd.sendResponse(status, event, transaction); } catch (Exception ignored) { /* dialog already closed */ }
        }
    }

    private static String payload(SIPRequest request) {
        if (!(request.getHeader(ContentTypeHeader.NAME) instanceof ContentTypeHeader type)
            || !"application".equalsIgnoreCase(type.getContentType()) || !"MANSRTSP".equalsIgnoreCase(type.getContentSubType()))
            throw new UnsupportedOperationException();
        byte[] raw = request.getRawContent();
        if (raw == null || raw.length == 0 || raw.length > 2048) throw new IllegalArgumentException();
        return new String(raw, StandardCharsets.US_ASCII);
    }

    // GB/T 28181 MANSRTSP uses the playback-relative NPT clock. Retain the original
    // archive end when omitted. Never forward caller text or ignore a second action.
    private static ArchiveControl.Action archiveCommand(SIPRequest request, long duration) {
        String body = payload(request);
        if (!body.matches("[\\t\\r\\n -~]+") || body.replace("\r\n", "").contains("\r")) throw new IllegalArgumentException();
        String[] lines = body.split("\\r?\\n");
        if (lines.length == 0) throw new IllegalArgumentException();
        var parameters = new HashMap<String, String>();
        for (int i = 1; i < lines.length; i++) {
            int split = lines[i].indexOf(':');
            if (split <= 0) throw new IllegalArgumentException();
            String key = lines[i].substring(0, split).trim().toLowerCase(Locale.ROOT);
            String value = lines[i].substring(split + 1).trim();
            if (value.isEmpty() || parameters.putIfAbsent(key, value) != null) throw new IllegalArgumentException();
        }
        String sequence = parameters.remove("cseq");
        if (sequence != null && !sequence.matches("[0-9]{1,10}")) throw new IllegalArgumentException();
        if (lines[0].matches("(?i)PAUSE +RTSP/1\\.0")) {
            String time = parameters.remove("pausetime");
            if (!parameters.isEmpty() || time != null && !"now".equalsIgnoreCase(time)) throw new IllegalArgumentException();
            return new ArchiveControl.Pause();
        }
        if (!lines[0].matches("(?i)PLAY +RTSP/1\\.0")) throw new IllegalArgumentException();
        String speed = parameters.remove("scale");
        String range = parameters.remove("range");
        if (!parameters.isEmpty() || speed != null && range != null) throw new IllegalArgumentException();
        if (speed != null) {
            if (!speed.matches("[0-9]+(?:\\.[0-9]+)?")) throw new IllegalArgumentException();
            double scale = Double.parseDouble(speed);
            if (!Double.isFinite(scale) || scale < 0.25 || scale > 8) throw new IllegalArgumentException();
            return new ArchiveControl.Speed(scale);
        }
        if (range == null || range.equalsIgnoreCase("npt=now-")) return new ArchiveControl.Resume();
        if (!range.matches("(?i)npt=[0-9]{1,5}-[0-9]{0,5}")) throw new IllegalArgumentException();
        int dash = range.indexOf('-');
        long from = Long.parseLong(range.substring(4, dash));
        long to = dash + 1 == range.length() ? duration : Long.parseLong(range.substring(dash + 1));
        if (from >= to || to > duration) throw new IllegalArgumentException();
        return new ArchiveControl.Seek(from, to);
    }

    static String normalizeBody(SIPRequest request) {
        String message = payload(request);
        if (message.matches("(?i)TEARDOWN +RTSP/1\\.0\\r?\\nCSeq: *[0-9]{1,10}(?:\\r?\\n){0,2}")) {
            return PlayActionEnums.PLAY_TEARDOWN.getControlBody();
        }
        var control = ManSrtspParser.parse(message);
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
