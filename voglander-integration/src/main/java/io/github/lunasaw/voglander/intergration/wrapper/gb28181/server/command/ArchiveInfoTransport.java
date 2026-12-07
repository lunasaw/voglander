package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command;

import gov.nist.javax.sip.DialogExt;
import gov.nist.javax.sip.header.HeaderFactoryImpl;
import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.sip.ClientTransaction;
import javax.sip.DialogState;
import javax.sip.TimeoutEvent;
import javax.sip.header.CSeqHeader;
import javax.sip.ResponseEvent;
import javax.sip.message.Request;
import javax.sip.message.Response;

/** Submit MANSRTSP only inside the existing playback dialog and complete on that specific transaction's final reply. */
@Component
public class ArchiveInfoTransport {
    private record Pending(CompletableFuture<Integer> result) {}
    private final Semaphore capacity = new Semaphore(64);

    public CompletableFuture<Integer> send(String callId, String body, int timeoutSeconds) {
        if (callId == null || callId.isBlank()) return CompletableFuture.completedFuture(481);
        if (body == null || body.length() > 2048) return CompletableFuture.completedFuture(400);
        var dialog = DialogRegistry.get(callId);
        if (!(dialog instanceof DialogExt ext) || dialog.getState() != DialogState.CONFIRMED) {
            return CompletableFuture.completedFuture(481);
        }
        if (!capacity.tryAcquire()) return CompletableFuture.completedFuture(503);
        ClientTransaction tx;
        try {
            Request req = dialog.createRequest(Request.INFO);
            req.setContent(body.getBytes(StandardCharsets.US_ASCII),
                new HeaderFactoryImpl().createContentTypeHeader("Application", "MANSRTSP"));
            tx = ext.getSipProvider().getNewClientTransaction(req);
        } catch (Exception ignored) {
            capacity.release();
            return CompletableFuture.completedFuture(502);
        }
        var result = new CompletableFuture<Integer>();
        // Keep the marker on this exact transaction, even after a timeout. Late INFO rejection
        // must not be passed to the SDK's generic dialog-deleting response path.
        tx.setApplicationData(new Pending(result));
        result.completeOnTimeout(Response.SERVER_TIMEOUT, timeoutSeconds, TimeUnit.SECONDS)
            .whenComplete((status, error) -> capacity.release());
        try { dialog.sendRequest(tx); } catch (Exception ignored) { result.complete(502); }
        return result;
    }

    public boolean handle(ResponseEvent event) {
        var transaction = event.getClientTransaction();
        var response = event.getResponse();
        if (transaction == null || !(transaction.getApplicationData() instanceof Pending request)
            || response == null || !(response.getHeader(CSeqHeader.NAME) instanceof CSeqHeader seq)
            || !Request.INFO.equals(seq.getMethod())) return false;
        int status = response.getStatusCode();
        if (status >= 200) request.result().complete(status);
        return true;
    }

    public boolean handle(TimeoutEvent event) {
        if (!event.isServerTransaction() && event.getClientTransaction() != null
            && event.getClientTransaction().getApplicationData() instanceof Pending request) {
            request.result().complete(Response.SERVER_TIMEOUT);
            return true;
        }
        return false;
    }
}
